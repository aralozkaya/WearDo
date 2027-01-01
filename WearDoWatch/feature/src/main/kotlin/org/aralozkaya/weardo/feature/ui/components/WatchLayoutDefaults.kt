package org.aralozkaya.weardo.feature.ui.components

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight

@Composable
fun rememberWatchListContentPadding(
    scaffoldPadding: PaddingValues,
    hasEdgeButton: Boolean,
): PaddingValues {
    val config = LocalConfiguration.current
    val layoutDirection = LocalLayoutDirection.current
    val isRound = config.isScreenRound
    val horiz = if (isRound) {
        (config.screenWidthDp * 0.052f).dp.coerceAtLeast(10.dp)
    } else {
        8.dp
    }
    val minTop = if (isRound) 30.dp else 16.dp
    val minBottom = if (isRound) {
        if (hasEdgeButton) 56.dp else 40.dp
    } else {
        if (hasEdgeButton) 52.dp else 20.dp
    }
    return PaddingValues(
        start = maxOf(scaffoldPadding.calculateStartPadding(layoutDirection), horiz),
        end = maxOf(scaffoldPadding.calculateEndPadding(layoutDirection), horiz),
        top = maxOf(scaffoldPadding.calculateTopPadding(), minTop),
        bottom = maxOf(scaffoldPadding.calculateBottomPadding(), minBottom),
    )
}

@Composable
fun WatchFieldLabel(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = if (enabled) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        },
        modifier = modifier.padding(start = 6.dp, top = 6.dp, bottom = 4.dp),
    )
}

fun TransformingLazyColumnScope.watchSectionHeader(
    key: String,
    title: String,
    transformationSpec: TransformationSpec,
    isFirst: Boolean = false,
) {
    item(key = key) {
        ListHeader(
            contentPadding = PaddingValues(
                start = 12.dp,
                end = 12.dp,
                top = if (isFirst) 4.dp else 14.dp,
                bottom = 6.dp,
            ),
            transformation = SurfaceTransformation(transformationSpec),
            modifier = Modifier.transformedHeight(this, transformationSpec),
        ) {
            Text(
                text = title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
