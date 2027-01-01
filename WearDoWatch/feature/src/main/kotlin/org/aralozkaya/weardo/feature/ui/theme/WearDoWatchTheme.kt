package org.aralozkaya.weardo.feature.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.MotionScheme
import androidx.wear.compose.material3.dynamicColorScheme
import org.aralozkaya.weardo.shared.model.ThemeMode

private val ExpressiveWatchDarkColorScheme = ColorScheme()

private val ExpressiveWatchLightColorScheme = ColorScheme(
    primary = Color(0xFF3F5AA9),
    primaryDim = Color(0xFF334B93),
    primaryContainer = Color(0xFFDCE1FF),
    onPrimary = Color(0xFFFFFFFF),
    onPrimaryContainer = Color(0xFF00164E),
    secondary = Color(0xFF575E71),
    secondaryDim = Color(0xFF484F61),
    secondaryContainer = Color(0xFFDCE2F9),
    onSecondary = Color(0xFFFFFFFF),
    onSecondaryContainer = Color(0xFF141B2C),
    tertiary = Color(0xFF006A60),
    tertiaryDim = Color(0xFF00554D),
    tertiaryContainer = Color(0xFF9EF2E4),
    onTertiary = Color(0xFFFFFFFF),
    onTertiaryContainer = Color(0xFF00201C),
    surfaceContainerLow = Color(0xFFF4F3FA),
    surfaceContainer = Color(0xFFEEEDF4),
    surfaceContainerHigh = Color(0xFFE8E7EF),
    onSurface = Color(0xFF1A1B21),
    onSurfaceVariant = Color(0xFF45464F),
    outline = Color(0xFF767680),
    outlineVariant = Color(0xFFC6C5D0),
    background = Color(0xFFFAF8FF),
    onBackground = Color(0xFF1A1B21),
    error = Color(0xFFBA1A1A),
    errorDim = Color(0xFF9B1414),
    errorContainer = Color(0xFFFFDAD6),
    onError = Color(0xFFFFFFFF),
    onErrorContainer = Color(0xFF410002),
)

@Composable
fun WearDoWatchTheme(
    themeMode: ThemeMode = ThemeMode.DARK,
    useDynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val darkTheme = when (themeMode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val resolvedColorScheme = if (darkTheme) {
        if (useDynamicColor) {
            dynamicColorScheme(context) ?: ExpressiveWatchDarkColorScheme
        } else {
            ExpressiveWatchDarkColorScheme
        }
    } else {
        ExpressiveWatchLightColorScheme
    }

    MaterialTheme(
        colorScheme = resolvedColorScheme,
        motionScheme = MotionScheme.expressive(),
        content = content,
    )
}
