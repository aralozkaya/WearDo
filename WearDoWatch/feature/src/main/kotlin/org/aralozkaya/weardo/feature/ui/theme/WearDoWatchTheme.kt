package org.aralozkaya.weardo.feature.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.MotionScheme
import androidx.wear.compose.material3.dynamicColorScheme
import org.aralozkaya.weardo.shared.model.ThemeMode

private val ExpressiveWatchColorScheme = ColorScheme()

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
