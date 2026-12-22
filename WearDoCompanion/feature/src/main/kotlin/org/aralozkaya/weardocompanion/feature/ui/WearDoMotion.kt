package org.aralozkaya.weardocompanion.feature.ui

import androidx.compose.animation.BoundsTransform
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Rect

/** Shared-bounds animation driven by the theme's non-bouncy effects motion token (Motion.md container transform has no overshoot). */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun rememberContainerTransformBounds(): BoundsTransform {
    val spec = MaterialTheme.motionScheme.defaultEffectsSpec<Rect>()
    return remember(spec) { BoundsTransform { _, _ -> spec } }
}
