package org.aralozkaya.weardo.feature.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.MotionScheme
import androidx.wear.compose.material3.dynamicColorScheme
import org.aralozkaya.weardo.shared.model.ThemeMode

private val ExpressiveWatchColorScheme = ColorScheme(
    primary = Color(0xFFB4C8FF),
    onPrimary = Color(0xFF002D6F),
    primaryContainer = Color(0xFF154596),
    onPrimaryContainer = Color(0xFFDBE2FF),
    secondary = Color(0xFFBFC6DC),
    onSecondary = Color(0xFF293041),
    secondaryContainer = Color(0xFF3F4659),
    onSecondaryContainer = Color(0xFFDBE2F9),
    tertiary = Color(0xFFE0BBDD),
    onTertiary = Color(0xFF412742),
    tertiaryContainer = Color(0xFF593D5A),
    onTertiaryContainer = Color(0xFFFDD7FA),
    background = Color(0xFF000000),
    onBackground = Color(0xFFE3E2E9),
    surfaceContainerLow = Color(0xFF13151B),
    surfaceContainer = Color(0xFF1B1E26),
    surfaceContainerHigh = Color(0xFF262933),
    onSurface = Color(0xFFE3E2E9),
    onSurfaceVariant = Color(0xFFC4C6D0),
    outline = Color(0xFF8E909A),
    outlineVariant = Color(0xFF444750),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
)

@Composable
fun WearDoWatchTheme(
    themeMode: ThemeMode = ThemeMode.DARK,
    useDynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val resolvedColorScheme = if (useDynamicColor) {
        dynamicColorScheme(context) ?: ExpressiveWatchColorScheme
    } else {
        ExpressiveWatchColorScheme
    }

    MaterialTheme(
        colorScheme = resolvedColorScheme,
        motionScheme = MotionScheme.expressive(),
        content = content,
    )
}
