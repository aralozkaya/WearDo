package org.aralozkaya.weardo.feature.tiles

import android.content.Context
import androidx.wear.protolayout.material3.ColorScheme
import androidx.wear.protolayout.material3.dynamicColorScheme

fun expressiveWatchTileColorScheme(): ColorScheme = ColorScheme()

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
