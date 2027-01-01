package org.aralozkaya.weardo.feature.ui.components

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.CircularProgressIndicator
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import kotlin.math.abs

@Composable
fun WearPullToRefreshBox(
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    isAtTop: () -> Boolean = { true },
    content: @Composable BoxScope.() -> Unit,
) {
    val density = LocalDensity.current
    val refreshingOffsetPx = remember(density) { with(density) { 52.dp.toPx() } }
    val triggerRawPx = remember(density) { with(density) { 68.dp.toPx() } }
    val indicatorRestTopPx = remember(density) { with(density) { 22.dp.toPx() } }
    val dragMultiplier = 0.55f

    fun dampedPullOffset(rawPx: Float): Float {
        if (rawPx <= 0f) return 0f
        val linear = rawPx * dragMultiplier
        if (linear <= refreshingOffsetPx) return linear
        val overshoot = ((linear - refreshingOffsetPx) / refreshingOffsetPx).coerceIn(0f, 2f)
        val tension = overshoot - (overshoot * overshoot) / 4f
        return refreshingOffsetPx + refreshingOffsetPx * 0.45f * tension
    }

    val coroutineScope = rememberCoroutineScope()
    var rawPullPx by remember { mutableFloatStateOf(0f) }
    var currentOffsetPx by remember { mutableFloatStateOf(if (isRefreshing) refreshingOffsetPx else 0f) }
    var isDragging by remember { mutableStateOf(false) }
    var usedNestedScroll by remember { mutableStateOf(false) }
    var gestureTriggeredRefresh by remember { mutableStateOf(false) }
    var refreshTriggerCount by remember { mutableIntStateOf(0) }
    var settleJob by remember { mutableStateOf<Job?>(null) }

    val currentOnRefresh by rememberUpdatedState(onRefresh)
    val currentIsRefreshing by rememberUpdatedState(isRefreshing)
    val currentIsAtTop by rememberUpdatedState(isAtTop)

    fun settleTo(targetPx: Float) {
        settleJob?.cancel()
        settleJob = coroutineScope.launch {
            animate(
                initialValue = currentOffsetPx,
                targetValue = targetPx,
                animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
            ) { value, _ ->
                currentOffsetPx = value
            }
        }
    }

    fun finishPullGesture() {
        val shouldTrigger = !gestureTriggeredRefresh &&
            !currentIsRefreshing &&
            (rawPullPx >= triggerRawPx || currentOffsetPx >= refreshingOffsetPx * 0.85f)
        rawPullPx = 0f
        isDragging = false
        if (shouldTrigger) {
            gestureTriggeredRefresh = true
            refreshTriggerCount++
            currentOnRefresh()
            settleTo(refreshingOffsetPx)
        } else {
            settleTo(if (currentIsRefreshing) refreshingOffsetPx else 0f)
        }
    }

    LaunchedEffect(isRefreshing, refreshTriggerCount) {
        if (isRefreshing) {
            if (!isDragging) {
                settleTo(refreshingOffsetPx)
            }
        } else if (!isDragging) {
            if (refreshTriggerCount > 0 && currentOffsetPx > 0f) {
                // Allow state collection to emit isRefreshing = true for active syncs,
                // while still settling back to 0 when a fast refresh finishes before composition observes true.
                withFrameNanos { }
                withFrameNanos { }
            }
            if (!currentIsRefreshing && !isDragging) {
                settleTo(0f)
            }
        }
    }

    val connection = remember(refreshingOffsetPx, triggerRawPx) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y < 0f && rawPullPx > 0f) {
                    val prevRaw = rawPullPx
                    val nextRaw = (prevRaw + available.y).coerceAtLeast(0f)
                    rawPullPx = nextRaw
                    settleJob?.cancel()
                    currentOffsetPx = dampedPullOffset(nextRaw)
                    if (nextRaw <= 0f) {
                        isDragging = false
                    }
                    return Offset(0f, nextRaw - prevRaw)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source == NestedScrollSource.UserInput &&
                    available.y > 0f &&
                    currentIsAtTop() &&
                    !currentIsRefreshing
                ) {
                    usedNestedScroll = true
                    isDragging = true
                    settleJob?.cancel()
                    rawPullPx += available.y
                    currentOffsetPx = dampedPullOffset(rawPullPx)
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (rawPullPx > 0f || isDragging) {
                    finishPullGesture()
                    return if (available.y > 0f) Velocity(0f, available.y) else Velocity.Zero
                }
                return Velocity.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (isDragging || rawPullPx > 0f) {
                    finishPullGesture()
                }
                return Velocity.Zero
            }
        }
    }

    val showIndicator by remember(refreshingOffsetPx) {
        derivedStateOf { currentIsRefreshing || currentOffsetPx > 1f }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .nestedScroll(connection)
            .pointerInput(refreshingOffsetPx, triggerRawPx) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Final)
                    gestureTriggeredRefresh = false
                    usedNestedScroll = false
                    val isAtTopOnDown = currentIsAtTop()
                    val startX = down.position.x
                    val startY = down.position.y
                    while (true) {
                        val event = awaitPointerEvent(pass = PointerEventPass.Final)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        val netDown = change.position.y - startY
                        val netHorizontal = abs(change.position.x - startX)
                        val isAtTopNow = currentIsAtTop()
                        if (change.pressed) {
                            if (!usedNestedScroll &&
                                !currentIsRefreshing &&
                                isAtTopOnDown &&
                                isAtTopNow &&
                                netDown > 0f &&
                                netDown > netHorizontal
                            ) {
                                isDragging = true
                                settleJob?.cancel()
                                rawPullPx = netDown
                                currentOffsetPx = dampedPullOffset(netDown)
                            } else if (!usedNestedScroll && (!isAtTopNow || netDown <= 0f) && isDragging) {
                                rawPullPx = 0f
                                currentOffsetPx = 0f
                                isDragging = false
                            }
                        } else {
                            if (isDragging || rawPullPx > 0f) {
                                finishPullGesture()
                            }
                            break
                        }
                    }
                }
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationY = currentOffsetPx
                },
        ) {
            content()
        }

        if (showIndicator) {
            val indicatorModifier = Modifier
                .align(Alignment.TopCenter)
                .size(28.dp)
                .graphicsLayer {
                    val offset = currentOffsetPx
                    val progress = (offset / refreshingOffsetPx).coerceIn(0f, 1f)
                    translationY = indicatorRestTopPx + (offset - refreshingOffsetPx) * 0.55f
                    val scale = 0.65f + 0.35f * progress
                    scaleX = scale
                    scaleY = scale
                    alpha = if (currentIsRefreshing) progress.coerceAtLeast(0.01f) else progress
                }
                .testTag(WearDoWatchTestTags.WATCH_PULL_REFRESH_INDICATOR)

            if (isRefreshing) {
                CircularProgressIndicator(modifier = indicatorModifier)
            } else {
                CircularProgressIndicator(
                    progress = { (currentOffsetPx / refreshingOffsetPx).coerceIn(0f, 1f) },
                    modifier = indicatorModifier,
                )
            }
        }
    }
}
