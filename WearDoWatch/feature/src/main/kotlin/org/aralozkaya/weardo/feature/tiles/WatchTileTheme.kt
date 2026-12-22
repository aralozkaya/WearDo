package org.aralozkaya.weardo.feature.tiles

import android.content.Context
import androidx.wear.protolayout.material3.ColorScheme
import androidx.wear.protolayout.material3.dynamicColorScheme
import androidx.wear.protolayout.types.argb

fun expressiveWatchTileColorScheme(): ColorScheme = ColorScheme(
    primary = 0xFFB4C8FF.argb,
    primaryDim = 0xFFB4C8FF.argb,
    primaryContainer = 0xFF154596.argb,
    onPrimary = 0xFF002D6F.argb,
    onPrimaryContainer = 0xFFDBE2FF.argb,
    secondary = 0xFFBFC6DC.argb,
    secondaryDim = 0xFFBFC6DC.argb,
    secondaryContainer = 0xFF3F4659.argb,
    onSecondary = 0xFF293041.argb,
    onSecondaryContainer = 0xFFDBE2F9.argb,
    tertiary = 0xFFE0BBDD.argb,
    tertiaryDim = 0xFFE0BBDD.argb,
    tertiaryContainer = 0xFF593D5A.argb,
    onTertiary = 0xFF412742.argb,
    onTertiaryContainer = 0xFFFDD7FA.argb,
    surfaceContainerLow = 0xFF13151B.argb,
    surfaceContainer = 0xFF1B1E26.argb,
    surfaceContainerHigh = 0xFF262933.argb,
    onSurface = 0xFFE3E2E9.argb,
    onSurfaceVariant = 0xFFC4C6D0.argb,
    outline = 0xFF8E909A.argb,
    outlineVariant = 0xFF444750.argb,
    background = 0xFF000000.argb,
    onBackground = 0xFFE3E2E9.argb,
    error = 0xFFFFB4AB.argb,
    errorDim = 0xFFFFB4AB.argb,
    errorContainer = 0xFF93000A.argb,
    onError = 0xFF690005.argb,
    onErrorContainer = 0xFFFFDAD6.argb,
)

fun resolveWatchTileColorScheme(
    context: Context,
    useDynamicColor: Boolean,
): ColorScheme {
    val fallback = expressiveWatchTileColorScheme()
    return if (useDynamicColor) {
        dynamicColorScheme(context, defaultColorScheme = fallback)
    } else {
        fallback
    }
}
