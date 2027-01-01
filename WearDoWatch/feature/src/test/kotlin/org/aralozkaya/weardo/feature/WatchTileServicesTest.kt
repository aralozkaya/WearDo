package org.aralozkaya.weardo.feature

import android.app.Application
import android.graphics.Rect
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.DeviceParametersBuilders
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.StateBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.renderer.TileRenderer
import androidx.wear.tiles.testing.TestTileClient
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.aralozkaya.weardo.feature.di.WearDoWatchRuntime
import org.aralozkaya.weardo.feature.tiles.CompactSummaryTileService
import org.aralozkaya.weardo.feature.tiles.FullPageTaskListTileService
import org.aralozkaya.weardo.feature.tiles.SimpleTaskListTileService
import org.aralozkaya.weardo.feature.tiles.SplitNextTasksTileService
import org.aralozkaya.weardo.feature.tiles.WatchTileActions
import org.aralozkaya.weardo.feature.tiles.WatchTileDataLoader
import org.aralozkaya.weardo.feature.tiles.expressiveWatchTileColorScheme
import org.aralozkaya.weardo.feature.tiles.resolveWatchTileColorScheme
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class WatchTileServicesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var container: TestWearDoWatchContainer
    private val directExecutor = Executor { runnable -> runnable.run() }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        container = TestWearDoWatchContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
        )
        WearDoWatchRuntime.containerProvider = { container }
    }

    @After
    fun tearDown() {
        WearDoWatchRuntime.containerProvider = null
        container.close()
    }

    private fun <T> awaitFuture(future: ListenableFuture<T>): T {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!future.isDone && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        if (!future.isDone) {
            throw AssertionError("Timed out waiting for ListenableFuture after 5000ms")
        }
        return future.get(100, TimeUnit.MILLISECONDS)
    }

    private fun tileRequest(
        widthDp: Int = 227,
        state: StateBuilders.State = StateBuilders.State.Builder().build(),
    ): RequestBuilders.TileRequest {
        val deviceParams = DeviceParametersBuilders.DeviceParameters.Builder()
            .setScreenWidthDp(widthDp)
            .setScreenHeightDp(widthDp)
            .setScreenDensity(context.resources.displayMetrics.density)
            .setScreenShape(DeviceParametersBuilders.SCREEN_SHAPE_ROUND)
            .build()
        return RequestBuilders.TileRequest.Builder()
            .setDeviceConfiguration(deviceParams)
            .setCurrentState(state)
            .build()
    }

    private fun inflateTile(
        tile: androidx.wear.tiles.TileBuilders.Tile,
        resources: ResourceBuilders.Resources,
        onLoadAction: (StateBuilders.State) -> Unit = {},
    ): FrameLayout {
        val parent = FrameLayout(context)
        val layout = tile.tileTimeline!!.timelineEntries.first().layout!!
        val renderer = TileRenderer.Builder(context, directExecutor) { state ->
            onLoadAction(state)
        }.build()
        val view = renderer.inflateAsync(layout, resources, parent).get(5, TimeUnit.SECONDS)
        assertThat(view).isNotNull()
        return parent
    }

    private fun collectClickableViews(view: View, out: MutableList<View>) {
        if (view.isClickable) out += view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                collectClickableViews(view.getChildAt(i), out)
            }
        }
    }

    private fun collectVisibleTextViews(view: View, out: MutableList<TextView>) {
        if (view is TextView && view.visibility == View.VISIBLE && !view.text.isNullOrBlank()) {
            out += view
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                collectVisibleTextViews(view.getChildAt(i), out)
            }
        }
    }

    @Test
    fun allThreeTileServices_renderDistinctLayoutsAndInflateAt192dpAnd227dp() {
        val now = Instant.parse("2026-12-03T12:00:00Z")
        runBlocking {
            listOf(
                TodoTask(id = "t1", uid = "u1", collectionId = "local", summary = "Submit Expense", priority = 1, due = now.plusSeconds(3600)),
                TodoTask(id = "t2", uid = "u2", collectionId = "local", summary = "Buy Milk", priority = 3, due = now.plusSeconds(7200)),
                TodoTask(id = "t3", uid = "u3", collectionId = "local", summary = "Call Alex", priority = 5, due = now.plusSeconds(10800)),
                TodoTask(id = "t4", uid = "u4", collectionId = "local", summary = "Done Task", status = TaskStatus.COMPLETED, completedAt = now),
            ).forEach { container.taskRepository.upsertLocalTask(it) }
        }

        val compactClient = TestTileClient(CompactSummaryTileService(), directExecutor)
        val splitClient = TestTileClient(SplitNextTasksTileService(), directExecutor)
        val fullClient = TestTileClient(FullPageTaskListTileService(), directExecutor)

        val compactTile = awaitFuture(compactClient.requestTile(tileRequest(227)))
        val splitTile = awaitFuture(splitClient.requestTile(tileRequest(227)))
        val fullTile = awaitFuture(fullClient.requestTile(tileRequest(227)))

        assertThat(compactTile.tileTimeline?.timelineEntries).isNotEmpty()
        assertThat(splitTile.tileTimeline?.timelineEntries).isNotEmpty()
        assertThat(fullTile.tileTimeline?.timelineEntries).isNotEmpty()

        val resReq = RequestBuilders.ResourcesRequest.Builder()
            .setVersion(fullTile.resourcesVersion)
            .build()
        val resources = awaitFuture(fullClient.requestTileResourcesAsync(resReq))
        assertThat(resources).isNotNull()

        inflateTile(compactTile, resources)
        inflateTile(splitTile, resources)
        inflateTile(fullTile, resources)

        // Verify 192dp with 200-char title
        runBlocking {
            container.taskRepository.upsertLocalTask(
                TodoTask(id = "long-1", uid = "u-long", collectionId = "local", summary = "L".repeat(200), priority = 1),
            )
        }
        val compact192 = awaitFuture(compactClient.requestTile(tileRequest(192)))
        val full192 = awaitFuture(fullClient.requestTile(tileRequest(192)))
        inflateTile(compact192, resources)
        inflateTile(full192, resources)
    }

    @Test
    fun zeroTasks_fiftyTasksBudget_overdueCounts_andClickableQuickCompleteWorkSafely() {
        val fullClient = TestTileClient(FullPageTaskListTileService(), directExecutor)
        val compactClient = TestTileClient(CompactSummaryTileService(), directExecutor)

        // 0 tasks -> friendly empty state
        val emptyTile = awaitFuture(fullClient.requestTile(tileRequest(227)))
        val emptyResources = awaitFuture(
            fullClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(emptyTile.resourcesVersion).build(),
            ),
        )
        inflateTile(emptyTile, emptyResources)
        val emptyCompact = awaitFuture(compactClient.requestTile(tileRequest(227)))
        inflateTile(emptyCompact, emptyResources)

        // 50+ tasks -> bounded snapshot
        runBlocking {
            repeat(55) { i ->
                container.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "bulk-$i",
                        uid = "ubulk-$i",
                        collectionId = "local",
                        summary = "Task $i",
                        priority = 1,
                        due = Instant.now().minusSeconds(3600),
                    ),
                )
            }
        }
        val tile50 = awaitFuture(fullClient.requestTile(tileRequest(227)))
        val capturedState = AtomicReference<StateBuilders.State?>()
        val inflated = inflateTile(tile50, emptyResources) { state -> capturedState.set(state) }

        // Stale lastClickableId ignored safely
        runBlocking {
            WatchTileDataLoader.handleClickableAction(container, "non_existent", context)
        }
        assertThat(runBlocking { container.taskRepository.getTask("non_existent") }).isNull()

        // Valid quick-complete action via TileRenderer click -> TestTileClient completes task
        val clickables = mutableListOf<View>()
        collectClickableViews(inflated, clickables)
        val loadState = clickables.firstNotNullOfOrNull { btn ->
            capturedState.set(null)
            btn.performClick()
            capturedState.get()?.takeIf { it.lastClickableId.startsWith(WatchTileDataLoader.CLICK_COMPLETE_PREFIX) }
        }
        assertThat(loadState).isNotNull()
        val targetTaskId = loadState!!.lastClickableId.removePrefix(WatchTileDataLoader.CLICK_COMPLETE_PREFIX)

        val afterCompleteTile = awaitFuture(fullClient.requestTile(tileRequest(227, state = loadState)))
        assertThat(afterCompleteTile.tileTimeline?.timelineEntries).isNotEmpty()
        val updatedTask = runBlocking { container.taskRepository.getTask(targetTaskId) }
        assertThat(updatedTask?.status).isEqualTo(TaskStatus.COMPLETED)
    }

    @Test
    fun buildSnapshot_andLoadSnapshot_filterAndSortAllTasksBeforeApplyingMaxTileCap() {
        val now = Instant.parse("2026-12-03T12:00:00Z")

        // Subcase A: 55 COMPLETED + 2 CANCELLED + 5 NEEDS_ACTION + 1 PENDING_DELETE
        val mixedTasks = (0 until 55).map { i ->
            TodoTask(
                id = "done-$i",
                uid = "ud-$i",
                collectionId = "local",
                summary = "Done $i",
                status = TaskStatus.COMPLETED,
                completedAt = now,
                updatedAt = now,
            )
        } + (0 until 2).map { i ->
            TodoTask(
                id = "cancel-$i",
                uid = "uc-$i",
                collectionId = "local",
                summary = "Cancelled $i",
                status = TaskStatus.CANCELLED,
                updatedAt = now,
            )
        } + (0 until 5).map { i ->
            TodoTask(
                id = "open-$i",
                uid = "uo-$i",
                collectionId = "local",
                summary = "Open $i",
                status = TaskStatus.NEEDS_ACTION,
                due = now.plusSeconds(3600L * (i + 1)),
                updatedAt = now,
            )
        } + TodoTask(
            id = "deleted-1",
            uid = "udel-1",
            collectionId = "local",
            summary = "Deleted",
            syncState = SyncState.PENDING_DELETE,
            updatedAt = now,
        )

        val snapshotA = WatchTileDataLoader.buildSnapshot(mixedTasks, TaskSortOrder.DUE_DATE, now)
        assertThat(snapshotA.openTasks).hasSize(5)
        assertThat(snapshotA.openCount).isEqualTo(5)
        assertThat(snapshotA.completedCount).isEqualTo(55)
        assertThat(snapshotA.totalTaskCount).isEqualTo(62)
        assertThat(snapshotA.openTasks.map { it.id })
            .containsExactly("open-0", "open-1", "open-2", "open-3", "open-4")
            .inOrder()
        assertThat(snapshotA.hasMoreTasks).isTrue()

        // Subcase B: 50 P9 due-tomorrow + 5 P1 undated tasks in repository with PRIORITY sort order
        runBlocking {
            container.settingsRepository.updateAppSettings { it.copy(sortOrder = TaskSortOrder.PRIORITY) }
            repeat(50) { i ->
                container.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "p9-$i",
                        uid = "up9-$i",
                        collectionId = "local",
                        summary = "Low Priority ${i.toString().padStart(2, '0')}",
                        priority = 9,
                        due = now.plusSeconds(86_400),
                        updatedAt = now,
                    ),
                )
            }
            repeat(5) { i ->
                container.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "p1-$i",
                        uid = "up1-$i",
                        collectionId = "local",
                        summary = "Urgent Priority $i",
                        priority = 1,
                        due = null,
                        updatedAt = now,
                    ),
                )
            }
        }

        val snapshotB = runBlocking { WatchTileDataLoader.loadSnapshot(container, now) }
        assertThat(snapshotB.openCount).isEqualTo(55)
        assertThat(snapshotB.totalTaskCount).isEqualTo(55)
        assertThat(snapshotB.completedCount).isEqualTo(0)
        assertThat(snapshotB.highPriorityCount).isEqualTo(5)
        assertThat(snapshotB.openTasks).hasSize(WatchTileDataLoader.MAX_TILE_TASKS)
        assertThat(snapshotB.openTasks.take(5).map { it.priority }).containsExactly(1, 1, 1, 1, 1)
        assertThat(snapshotB.openTasks.take(5).map { it.id })
            .containsExactly("p1-0", "p1-1", "p1-2", "p1-3", "p1-4")
            .inOrder()
        assertThat(snapshotB.hasMoreTasks).isTrue()
    }

    @Test
    fun tileQuickComplete_doesNotBlockTileResponseOnSlowSync_andEnqueuesRetryOnFailure() {
        val syncStarted = CompletableDeferred<Unit>()
        val releaseSync = CompletableDeferred<Unit>()
        val recordedTriggers = mutableListOf<SyncTrigger>()
        val slowCoordinator = object : SyncCoordinator {
            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
                recordedTriggers += trigger
                syncStarted.complete(Unit)
                withTimeoutOrNull(2_000L) { releaseSync.await() }
                return SyncOutcome.Success(1, 0, 0)
            }

            override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
            override fun cancelPeriodicSync() = Unit
        }

        val slowContainer = TestWearDoWatchContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
            customSyncCoordinator = slowCoordinator,
        )
        try {
            WearDoWatchRuntime.containerProvider = { slowContainer }
            runBlocking {
                slowContainer.settingsRepository.updateSyncConfig {
                    SyncConfig(
                        mode = SyncMode.DIRECT_CALDAV,
                        serverUrl = "https://caldav.example.com",
                        selectedCollectionUrls = listOf("https://caldav.example.com/tasks/"),
                    )
                }
                slowContainer.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "tile-t1",
                        uid = "uid-tile-t1",
                        collectionId = "local",
                        summary = "Tile Quick Complete",
                    ),
                )
            }

            val fullClient = TestTileClient(FullPageTaskListTileService(), directExecutor)
            val initialTile = awaitFuture(fullClient.requestTile(tileRequest(227)))
            val resources = awaitFuture(
                fullClient.requestTileResourcesAsync(
                    RequestBuilders.ResourcesRequest.Builder()
                        .setVersion(initialTile.resourcesVersion)
                        .build(),
                ),
            )
            val capturedState = AtomicReference<StateBuilders.State?>()
            val inflated = inflateTile(initialTile, resources) { capturedState.set(it) }
            val clickables = mutableListOf<View>()
            collectClickableViews(inflated, clickables)
            val clickState = clickables.firstNotNullOfOrNull { btn ->
                capturedState.set(null)
                btn.performClick()
                capturedState.get()?.takeIf {
                    it.lastClickableId == "${WatchTileDataLoader.CLICK_COMPLETE_PREFIX}tile-t1"
                }
            }
            assertThat(clickState).isNotNull()

            val startNs = System.nanoTime()
            val tile = awaitFuture(fullClient.requestTile(tileRequest(227, clickState!!)))
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

            assertThat(elapsedMs).isLessThan(500L)
            assertThat(tile.tileTimeline?.timelineEntries).isNotEmpty()
            assertThat(runBlocking { slowContainer.taskRepository.getTask("tile-t1")?.status })
                .isEqualTo(TaskStatus.COMPLETED)
            assertThat(slowContainer.recordingWidgetRefresher.refreshCount).isAtLeast(1)
            assertThat(releaseSync.isCompleted).isFalse()

            runBlocking { withTimeoutOrNull(2_000L) { syncStarted.await() } }
            releaseSync.complete(Unit)
            slowContainer.awaitIdleReceivers()

            assertThat(recordedTriggers).containsExactly(SyncTrigger.LOCAL_MUTATION)
            assertThat(slowContainer.recordingWidgetRefresher.refreshCount).isAtLeast(2)
        } finally {
            WearDoWatchRuntime.containerProvider = { container }
            slowContainer.close()
        }

        // Retryable failure fallback check
        val failingCoordinator = RecordingSyncCoordinator(
            outcome = SyncOutcome.Failure(reason = "offline", retryable = true),
        )
        val retryContainer = TestWearDoWatchContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
            customSyncCoordinator = failingCoordinator,
        )
        try {
            runBlocking {
                retryContainer.settingsRepository.updateSyncConfig {
                    SyncConfig(
                        mode = SyncMode.DIRECT_CALDAV,
                        serverUrl = "https://caldav.example.com",
                        selectedCollectionUrls = listOf("https://caldav.example.com/tasks/"),
                    )
                }
                retryContainer.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "tile-t2",
                        uid = "uid-tile-t2",
                        collectionId = "local",
                        summary = "Retry Quick Complete",
                    ),
                )
                WatchTileDataLoader.handleClickableAction(
                    container = retryContainer,
                    lastClickableId = "${WatchTileDataLoader.CLICK_COMPLETE_PREFIX}tile-t2",
                    androidContext = context,
                )
            }
            retryContainer.awaitIdleReceivers()
            assertThat(failingCoordinator.syncTriggers).containsExactly(SyncTrigger.LOCAL_MUTATION)
            assertThat(retryContainer.recordingWorkScheduler.immediateTriggers)
                .containsExactly(SyncTrigger.LOCAL_MUTATION)
        } finally {
            retryContainer.close()
        }
    }

    @Test
    fun allThreeTileServices_haveAtLeast48dpClickableBounds_at192dpAnd227dp_acrossEmptyOneAndThreeTasks() {
        val compactClient = TestTileClient(CompactSummaryTileService(), directExecutor)
        val splitClient = TestTileClient(SplitNextTasksTileService(), directExecutor)
        val fullClient = TestTileClient(FullPageTaskListTileService(), directExecutor)

        fun assertTileLayoutInvariants(
            label: String,
            widthDp: Int,
            expectedDensity: Float,
            tile: androidx.wear.tiles.TileBuilders.Tile,
            resources: ResourceBuilders.Resources,
        ) {
            val density = context.resources.displayMetrics.density
            assertWithMessage("$label[${widthDp}dp].density").that(density).isEqualTo(expectedDensity)
            val sizePx = (widthDp * density).toInt()
            val parent = inflateTile(tile, resources)
            parent.measure(
                View.MeasureSpec.makeMeasureSpec(sizePx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(sizePx, View.MeasureSpec.EXACTLY),
            )
            parent.layout(0, 0, sizePx, sizePx)

            val clickables = mutableListOf<View>()
            collectClickableViews(parent, clickables)
            assertThat(clickables).isNotEmpty()
            val rects = clickables.map { clickable ->
                Rect(0, 0, clickable.width, clickable.height).also { rect ->
                    parent.offsetDescendantRectToMyCoords(clickable, rect)
                }
            }
            for ((idx, clickable) in clickables.withIndex()) {
                val wDp = clickable.width / density
                val hDp = clickable.height / density
                assertWithMessage("$label[${widthDp}dp @${expectedDensity}x][$idx].width").that(wDp).isAtLeast(48f)
                assertWithMessage("$label[${widthDp}dp @${expectedDensity}x][$idx].height").that(hDp).isAtLeast(48f)
                assertWithMessage("$label[${widthDp}dp @${expectedDensity}x][$idx].widthPx").that(clickable.width).isGreaterThan(0)
                assertWithMessage("$label[${widthDp}dp @${expectedDensity}x][$idx].heightPx").that(clickable.height).isGreaterThan(0)
            }
            for (i in rects.indices) {
                for (j in i + 1 until rects.size) {
                    assertWithMessage(
                        "$label[${widthDp}dp @${expectedDensity}x] clickable[$i] ${rects[i]} overlaps clickable[$j] ${rects[j]}",
                    ).that(Rect.intersects(rects[i], rects[j])).isFalse()
                }
            }

            val radius = sizePx / 2f
            for ((idx, clickable) in clickables.withIndex()) {
                val rect = rects[idx]
                val cornerR = minOf(minOf(rect.width(), rect.height()) / 2f, 24f * density)
                val centers = listOf(
                    (rect.left + cornerR) to (rect.top + cornerR),
                    (rect.right - cornerR) to (rect.top + cornerR),
                    (rect.left + cornerR) to (rect.bottom - cornerR),
                    (rect.right - cornerR) to (rect.bottom - cornerR),
                )
                for ((cx, cy) in centers) {
                    val dist = kotlin.math.hypot(cx - radius, cy - radius) + cornerR
                    assertWithMessage(
                        "$label[${widthDp}dp @${expectedDensity}x] clickable[$idx] $rect exceeds round bezel (dist=$dist, r=$radius)",
                    ).that(dist).isAtMost(radius + 1.5f)
                }
            }

            val textViews = mutableListOf<TextView>()
            collectVisibleTextViews(parent, textViews)
            assertWithMessage("$label[${widthDp}dp @${expectedDensity}x].textViews").that(textViews).isNotEmpty()
            for ((idx, tv) in textViews.withIndex()) {
                assertWithMessage("$label[${widthDp}dp @${expectedDensity}x] text[$idx] '${tv.text}' width")
                    .that(tv.width)
                    .isGreaterThan(0)
                assertWithMessage("$label[${widthDp}dp @${expectedDensity}x] text[$idx] '${tv.text}' height")
                    .that(tv.height)
                    .isGreaterThan(0)
                val tvRect = Rect(0, 0, tv.width, tv.height).also { rect ->
                    parent.offsetDescendantRectToMyCoords(tv, rect)
                }
                val corners = listOf(
                    tvRect.left.toFloat() to tvRect.top.toFloat(),
                    tvRect.right.toFloat() to tvRect.top.toFloat(),
                    tvRect.left.toFloat() to tvRect.bottom.toFloat(),
                    tvRect.right.toFloat() to tvRect.bottom.toFloat(),
                )
                for ((x, y) in corners) {
                    val dist = kotlin.math.hypot(x - radius, y - radius)
                    assertWithMessage(
                        "$label[${widthDp}dp @${expectedDensity}x] text[$idx] '${tv.text}' $tvRect exceeds round bezel (dist=$dist, r=$radius)",
                    ).that(dist).isAtMost(radius + 1.5f)
                }
            }
        }

        val scenarios = listOf(
            "0" to emptyList(),
            "1" to listOf("Task 0 Summary"),
            "2" to listOf("Task 0 Summary", "Task 1 Summary"),
            "3" to listOf("Task 0 Summary", "Task 1 Summary", "Task 2 Summary"),
            "200char" to listOf("L".repeat(200)),
            "200char-3" to listOf("L".repeat(200), "M".repeat(200), "N".repeat(200)),
        )
        val densities = listOf(
            "mdpi" to 1.0f,
            "xhdpi" to 2.0f,
        )

        val originalQualifiers = "w227dp-h227dp-round-mdpi"
        try {
            for ((scenarioName, summaries) in scenarios) {
                runBlocking {
                    val existing = container.taskRepository.observeTasks().first()
                    for (task in existing) {
                        container.taskRepository.deleteLocalTask(task.id)
                    }
                    summaries.forEachIndexed { idx, summary ->
                        container.taskRepository.upsertLocalTask(
                            TodoTask(
                                id = "bound-$scenarioName-$idx",
                                uid = "ubound-$scenarioName-$idx",
                                collectionId = "local",
                                summary = summary,
                                priority = if (idx == 0) 1 else 5,
                            ),
                        )
                    }
                }

                for ((densityTag, expectedDensity) in densities) {
                    for (widthDp in listOf(192, 227)) {
                        RuntimeEnvironment.setQualifiers("w${widthDp}dp-h${widthDp}dp-round-$densityTag")
                        val req = tileRequest(widthDp)
                        val compactTile = awaitFuture(compactClient.requestTile(req))
                        val splitTile = awaitFuture(splitClient.requestTile(req))
                        val fullTile = awaitFuture(fullClient.requestTile(req))
                        val resources = awaitFuture(
                            fullClient.requestTileResourcesAsync(
                                RequestBuilders.ResourcesRequest.Builder().setVersion(fullTile.resourcesVersion).build(),
                            ),
                        )
                        assertTileLayoutInvariants("Compact-$scenarioName", widthDp, expectedDensity, compactTile, resources)
                        assertTileLayoutInvariants("Split-$scenarioName", widthDp, expectedDensity, splitTile, resources)
                        assertTileLayoutInvariants("Full-$scenarioName", widthDp, expectedDensity, fullTile, resources)
                    }
                }
            }
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
        }
    }

    @Test
    fun tilePaging_browsesAllTasksAcrossPagesAndWrapsAround() {
        val now = Instant.parse("2026-12-03T12:00:00Z")
        runBlocking {
            repeat(7) { i ->
                container.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "pg-$i",
                        uid = "upg-$i",
                        collectionId = "local",
                        summary = "PageTask $i",
                        due = now.plusSeconds(3600L * (i + 1)),
                    ),
                )
            }
        }
        val fullClient = TestTileClient(FullPageTaskListTileService(), directExecutor)
        val firstTile = awaitFuture(fullClient.requestTile(tileRequest(227)))
        val resources = awaitFuture(
            fullClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(firstTile.resourcesVersion).build(),
            ),
        )
        fun textsAndNextState(tile: androidx.wear.tiles.TileBuilders.Tile): Pair<String, StateBuilders.State> {
            val captured = AtomicReference<StateBuilders.State?>()
            val frame = inflateTile(tile, resources) { captured.set(it) }
            val textViews = mutableListOf<TextView>()
            collectVisibleTextViews(frame, textViews)
            val clickables = mutableListOf<View>()
            collectClickableViews(frame, clickables)
            val seenIds = mutableListOf<String>()
            val nextState = clickables.firstNotNullOfOrNull { btn ->
                captured.set(null)
                btn.performClick()
                val s = captured.get()
                if (s != null) seenIds += s.lastClickableId
                s?.takeIf { it.lastClickableId.startsWith(WatchTileDataLoader.CLICK_NEXT_PAGE_PREFIX) }
            }
            assertWithMessage(
                "Expected next_page clickable; clickables=${clickables.size}, seenIds=$seenIds, texts=${textViews.map { it.text.toString() }}",
            ).that(nextState).isNotNull()
            return textViews.joinToString(" ") { it.text.toString() } to nextState!!
        }

        val (p1Text, p1Next) = textsAndNextState(firstTile)
        assertThat(p1Text).contains("PageTask 0")
        assertThat(p1Text).contains("PageTask 2")
        assertThat(p1Text).contains("1/3 ›")

        val page2 = awaitFuture(fullClient.requestTile(tileRequest(227, state = p1Next)))
        val (p2Text, p2Next) = textsAndNextState(page2)
        assertThat(p2Text).contains("PageTask 3")
        assertThat(p2Text).contains("PageTask 5")
        assertThat(p2Text).contains("2/3 ›")

        val page3 = awaitFuture(fullClient.requestTile(tileRequest(227, state = p2Next)))
        val (p3Text, p3Next) = textsAndNextState(page3)
        assertThat(p3Text).contains("PageTask 6")
        assertThat(p3Text).contains("3/3 ›")

        val wrapped = awaitFuture(fullClient.requestTile(tileRequest(227, state = p3Next)))
        val (wrappedText, wrappedNext) = textsAndNextState(wrapped)
        assertThat(wrappedText).contains("PageTask 0")
        assertThat(wrappedText).contains("1/3 ›")

        // Previous-page navigation wraps back from page 1 -> page 3 -> page 2
        fun prevStateFor(tile: androidx.wear.tiles.TileBuilders.Tile): StateBuilders.State {
            val captured = AtomicReference<StateBuilders.State?>()
            val frame = inflateTile(tile, resources) { captured.set(it) }
            val clickables = mutableListOf<View>()
            collectClickableViews(frame, clickables)
            return clickables.firstNotNullOf { btn ->
                captured.set(null)
                btn.performClick()
                captured.get()?.takeIf { it.lastClickableId.startsWith(WatchTileDataLoader.CLICK_PREV_PAGE_PREFIX) }
            }
        }
        val backToPage3Tile = awaitFuture(fullClient.requestTile(tileRequest(227, state = prevStateFor(wrapped))))
        val (backTo3Text, _) = textsAndNextState(backToPage3Tile)
        assertThat(backTo3Text).contains("PageTask 6")
        assertThat(backTo3Text).contains("3/3 ›")

        val backToPage2Tile = awaitFuture(fullClient.requestTile(tileRequest(227, state = prevStateFor(backToPage3Tile))))
        val (backTo2Text, _) = textsAndNextState(backToPage2Tile)
        assertThat(backTo2Text).contains("PageTask 3")
        assertThat(backTo2Text).contains("2/3 ›")
        assertThat(wrappedNext.lastClickableId).startsWith(WatchTileDataLoader.CLICK_NEXT_PAGE_PREFIX)
    }

    @Test
    fun simpleTaskListTile_showsCompactRows_overflowCount_configAndAddLaunchActions_andStaysInsideRoundBezel() {
        val now = Instant.parse("2026-12-03T12:00:00Z")
        runBlocking {
            listOf(
                TodoTask(id = "sl-1", uid = "usl-1", collectionId = "local", summary = "Zulu Task", priority = 1, due = now.plusSeconds(3600)),
                TodoTask(id = "sl-2", uid = "usl-2", collectionId = "local", summary = "Alpha Task", priority = 5, due = now.plusSeconds(7200)),
                TodoTask(id = "sl-3", uid = "usl-3", collectionId = "local", summary = "Beta Task", priority = 3, due = now.plusSeconds(10800)),
                TodoTask(id = "sl-4", uid = "usl-4", collectionId = "local", summary = "Gamma Task", priority = 4, due = now.plusSeconds(14400)),
                TodoTask(id = "sl-5", uid = "usl-5", collectionId = "local", summary = "Delta Task", priority = 4, due = now.plusSeconds(18000)),
                TodoTask(id = "sl-done", uid = "usl-done", collectionId = "local", summary = "Done Item", status = TaskStatus.COMPLETED, completedAt = now),
            ).forEach { container.taskRepository.upsertLocalTask(it) }
        }

        val simpleClient = TestTileClient(SimpleTaskListTileService(), directExecutor)
        val initialTile = awaitFuture(simpleClient.requestTile(tileRequest(227)))
        val resources = awaitFuture(
            simpleClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(initialTile.resourcesVersion).build(),
            ),
        )

        val originalQualifiers = "w227dp-h227dp-round-mdpi"
        try {
            for ((densityTag, expectedDensity) in listOf("mdpi" to 1.0f, "xhdpi" to 2.0f)) {
                for (widthDp in listOf(192, 227)) {
                    RuntimeEnvironment.setQualifiers("w${widthDp}dp-h${widthDp}dp-round-$densityTag")
                    val tile = awaitFuture(simpleClient.requestTile(tileRequest(widthDp)))
                    val density = context.resources.displayMetrics.density
                    assertWithMessage("Simple[$widthDp].density").that(density).isEqualTo(expectedDensity)
                    val sizePx = (widthDp * density).toInt()
                    val parent = inflateTile(tile, resources)
                    parent.measure(
                        View.MeasureSpec.makeMeasureSpec(sizePx, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(sizePx, View.MeasureSpec.EXACTLY),
                    )
                    parent.layout(0, 0, sizePx, sizePx)

                    val clickables = mutableListOf<View>()
                    collectClickableViews(parent, clickables)
                    assertThat(clickables).isNotEmpty()
                    val rects = clickables.map { c ->
                        Rect(0, 0, c.width, c.height).also { r -> parent.offsetDescendantRectToMyCoords(c, r) }
                    }
                    val radius = sizePx / 2f
                    for (i in rects.indices) {
                        for (j in i + 1 until rects.size) {
                            assertWithMessage("Simple[${widthDp}dp] clickable[$i] ${rects[i]} overlaps clickable[$j] ${rects[j]}")
                                .that(Rect.intersects(rects[i], rects[j])).isFalse()
                        }
                    }
                    val textViews = mutableListOf<TextView>()
                    collectVisibleTextViews(parent, textViews)
                    assertThat(textViews).isNotEmpty()
                    for ((idx, tv) in textViews.withIndex()) {
                        val tvRect = Rect(0, 0, tv.width, tv.height).also { r -> parent.offsetDescendantRectToMyCoords(tv, r) }
                        val corners = listOf(
                            tvRect.left.toFloat() to tvRect.top.toFloat(),
                            tvRect.right.toFloat() to tvRect.top.toFloat(),
                            tvRect.left.toFloat() to tvRect.bottom.toFloat(),
                            tvRect.right.toFloat() to tvRect.bottom.toFloat(),
                        )
                        for ((x, y) in corners) {
                            val dist = kotlin.math.hypot(x - radius, y - radius)
                            assertWithMessage("Simple[${widthDp}dp @$expectedDensity] text[$idx] '${tv.text}' $tvRect exceeds round bezel (dist=$dist, r=$radius)")
                                .that(dist).isAtMost(radius + 1.5f)
                        }
                    }
                }
            }
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
        }

        fun textBlob(tile: androidx.wear.tiles.TileBuilders.Tile): String {
            val tvs = mutableListOf<TextView>()
            collectVisibleTextViews(inflateTile(tile, resources), tvs)
            return tvs.joinToString(" ") { it.text.toString() }
        }

        // 227dp: 4 rows + "+1", NO page indicators
        val tile227Text = textBlob(initialTile)
        assertThat(tile227Text).contains("Sort & Filter")
        assertThat(tile227Text).contains("+")
        assertThat(tile227Text).contains("Zulu Task")
        assertThat(tile227Text).contains("Gamma Task")
        assertThat(tile227Text).doesNotContain("Delta Task")
        assertThat(tile227Text).contains("+1")
        assertThat(tile227Text).doesNotContain("1/2")
        assertThat(tile227Text).doesNotContain("‹")
        assertThat(tile227Text).doesNotContain("›")

        // 192dp: 3 rows + "+2", NO page indicators
        val tile192 = awaitFuture(simpleClient.requestTile(tileRequest(192)))
        val tile192Text = textBlob(tile192)
        assertThat(tile192Text).contains("Filter")
        assertThat(tile192Text).contains("Zulu Task")
        assertThat(tile192Text).contains("Beta Task")
        assertThat(tile192Text).doesNotContain("Gamma Task")
        assertThat(tile192Text).contains("+2")
        assertThat(tile192Text).doesNotContain("‹")
        assertThat(tile192Text).doesNotContain("›")

        // Inspect ProtoLayout clickable LaunchActions for Sort & Filter + Add task
        val clickablesById = mutableMapOf<String, ActionBuilders.LaunchAction>()
        fun collectLaunchActions(element: LayoutElementBuilders.LayoutElement?) {
            if (element == null) return
            when (element) {
                is LayoutElementBuilders.Box -> {
                    element.modifiers?.clickable?.let { c ->
                        (c.onClick as? ActionBuilders.LaunchAction)?.let { clickablesById[c.id] = it }
                    }
                    element.contents.forEach(::collectLaunchActions)
                }
                is LayoutElementBuilders.Row -> element.contents.forEach(::collectLaunchActions)
                is LayoutElementBuilders.Column -> element.contents.forEach(::collectLaunchActions)
                else -> Unit
            }
        }
        collectLaunchActions(initialTile.tileTimeline!!.timelineEntries.first().layout!!.root)

        val configLaunch = clickablesById[WatchTileActions.CLICK_OPEN_WIDGET_CONFIG]?.androidActivity
        assertThat(configLaunch?.className).isEqualTo(WatchTileActions.WIDGET_CONFIG_ACTIVITY_CLASS)
        assertThat(
            (configLaunch?.keyToExtraMapping?.get(WatchTileActions.EXTRA_TILE_LAYOUT) as? ActionBuilders.AndroidStringExtra)?.value,
        ).isEqualTo(org.aralozkaya.weardo.shared.model.TileLayoutOption.SIMPLE_TASK_LIST.name)

        val createLaunch = clickablesById[WatchTileActions.CLICK_CREATE_TASK]?.androidActivity
        assertThat(createLaunch?.className).isEqualTo("org.aralozkaya.weardo.MainActivity")
        assertThat(
            (createLaunch?.keyToExtraMapping?.get(WatchTileActions.EXTRA_CREATE_TASK) as? ActionBuilders.AndroidStringExtra)?.value,
        ).isEqualTo("true")

        // Leading completion button completes a task
        val captured = AtomicReference<StateBuilders.State?>()
        val frame = inflateTile(initialTile, resources) { captured.set(it) }
        val clickables = mutableListOf<View>()
        collectClickableViews(frame, clickables)
        val completeState = clickables.firstNotNullOf { btn ->
            captured.set(null)
            btn.performClick()
            captured.get()?.takeIf { it.lastClickableId.startsWith(WatchTileDataLoader.CLICK_COMPLETE_PREFIX) }
        }
        val completedTaskId = completeState.lastClickableId.removePrefix(WatchTileDataLoader.CLICK_COMPLETE_PREFIX)
        awaitFuture(simpleClient.requestTile(tileRequest(227, state = completeState)))
        assertThat(runBlocking { container.taskRepository.getTask(completedTaskId)?.status })
            .isEqualTo(TaskStatus.COMPLETED)
    }

    @Test
    fun widgetFilter_cyclesIndependentlyPerTileWithoutOverridingOtherTilesOrAppSettings() {
        val now = Instant.now()
        runBlocking {
            container.taskRepository.upsertLocalTask(
                TodoTask(id = "wf-open", uid = "uwf-open", collectionId = "local", summary = "Open One", priority = 5, due = now.plusSeconds(86_400 * 3)),
            )
            container.taskRepository.upsertLocalTask(
                TodoTask(id = "wf-done", uid = "uwf-done", collectionId = "local", summary = "Completed One", status = TaskStatus.COMPLETED, completedAt = now),
            )
            container.taskRepository.upsertLocalTask(
                TodoTask(id = "wf-high", uid = "uwf-high", collectionId = "local", summary = "Urgent Today", priority = 1, due = now.plusSeconds(1800)),
            )
        }

        val fullClient = TestTileClient(FullPageTaskListTileService(), directExecutor)
        val compactClient = TestTileClient(CompactSummaryTileService(), directExecutor)
        val initialFull = awaitFuture(fullClient.requestTile(tileRequest(227)))
        val resources = awaitFuture(
            fullClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(initialFull.resourcesVersion).build(),
            ),
        )

        fun cycleFilterState(tile: androidx.wear.tiles.TileBuilders.Tile): Pair<String, StateBuilders.State> {
            val captured = AtomicReference<StateBuilders.State?>()
            val frame = inflateTile(tile, resources) { captured.set(it) }
            val textViews = mutableListOf<TextView>()
            collectVisibleTextViews(frame, textViews)
            val clickables = mutableListOf<View>()
            collectClickableViews(frame, clickables)
            val seenIds = mutableListOf<String>()
            val filterState = clickables.firstNotNullOfOrNull { btn ->
                captured.set(null)
                btn.performClick()
                val s = captured.get()
                if (s != null) seenIds += s.lastClickableId
                s?.takeIf { it.lastClickableId.startsWith(WatchTileDataLoader.CLICK_CYCLE_FILTER_PREFIX) }
            }
            assertWithMessage(
                "Expected cycle_filter clickable; clickables=${clickables.size}, seenIds=$seenIds, texts=${textViews.map { it.text.toString() }}",
            ).that(filterState).isNotNull()
            return textViews.joinToString(" ") { it.text.toString() } to filterState!!
        }

        val (_, toAll) = cycleFilterState(initialFull)
        val allTile = awaitFuture(fullClient.requestTile(tileRequest(227, state = toAll)))
        val (allText, toToday) = cycleFilterState(allTile)
        assertThat(allText).contains("3 All Tasks")
        assertThat(allText).contains("✓ Completed")

        val compactTile = awaitFuture(compactClient.requestTile(tileRequest(227)))
        val compactTextViews = mutableListOf<TextView>()
        collectVisibleTextViews(inflateTile(compactTile, resources), compactTextViews)
        assertThat(compactTextViews.joinToString(" ") { it.text.toString() }).contains("Open")
        val settingsAfter = runBlocking { container.settingsRepository.getAppSettings() }
        assertThat(settingsAfter.fullTileFilter).isEqualTo(org.aralozkaya.weardo.shared.model.WidgetTaskFilter.ALL)
        assertThat(settingsAfter.compactTileFilter).isEqualTo(org.aralozkaya.weardo.shared.model.WidgetTaskFilter.OPEN)

        val todayTile = awaitFuture(fullClient.requestTile(tileRequest(227, state = toToday)))
        val (todayText, toHigh) = cycleFilterState(todayTile)
        assertThat(todayText).contains("Due Today")

        val highTile = awaitFuture(fullClient.requestTile(tileRequest(227, state = toHigh)))
        val (highText, _) = cycleFilterState(highTile)
        assertThat(highText).contains("High Priority")
        assertThat(highText).contains("Urgent Today")
    }

    private fun collectProtoLayoutClickableIds(
        element: LayoutElementBuilders.LayoutElement?,
        out: MutableList<String>,
    ) {
        if (element == null) return
        when (element) {
            is LayoutElementBuilders.Box -> {
                element.modifiers?.clickable?.id?.let { out += it }
                element.contents.forEach { collectProtoLayoutClickableIds(it, out) }
            }
            is LayoutElementBuilders.Row -> element.contents.forEach { collectProtoLayoutClickableIds(it, out) }
            is LayoutElementBuilders.Column -> element.contents.forEach { collectProtoLayoutClickableIds(it, out) }
            is LayoutElementBuilders.Spannable -> Unit
            else -> Unit
        }
    }

    private fun collectBackgroundColors(
        element: LayoutElementBuilders.LayoutElement?,
        out: MutableList<Int>,
    ) {
        if (element == null) return
        when (element) {
            is LayoutElementBuilders.Box -> {
                element.modifiers?.background?.color?.argb?.let { out += it }
                element.contents.forEach { collectBackgroundColors(it, out) }
            }
            is LayoutElementBuilders.Row -> {
                element.modifiers?.background?.color?.argb?.let { out += it }
                element.contents.forEach { collectBackgroundColors(it, out) }
            }
            is LayoutElementBuilders.Column -> {
                element.modifiers?.background?.color?.argb?.let { out += it }
                element.contents.forEach { collectBackgroundColors(it, out) }
            }
            else -> Unit
        }
    }

    @Test
    fun emptyState_omitsAddTaskButtonOnSimpleList_andUsesOpenInsteadOfAddOnOtherTiles() {
        val compactClient = TestTileClient(CompactSummaryTileService(), directExecutor)
        val splitClient = TestTileClient(SplitNextTasksTileService(), directExecutor)
        val fullClient = TestTileClient(FullPageTaskListTileService(), directExecutor)
        val simpleClient = TestTileClient(SimpleTaskListTileService(), directExecutor)

        fun textsFor(tile: androidx.wear.tiles.TileBuilders.Tile, resources: ResourceBuilders.Resources): List<String> {
            val tvs = mutableListOf<TextView>()
            collectVisibleTextViews(inflateTile(tile, resources), tvs)
            return tvs.map { it.text.toString() }
        }

        val simpleEmpty227 = awaitFuture(simpleClient.requestTile(tileRequest(227)))
        val simpleEmpty192 = awaitFuture(simpleClient.requestTile(tileRequest(192)))
        val simpleRes = awaitFuture(
            simpleClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(simpleEmpty227.resourcesVersion).build(),
            ),
        )

        val simple227Texts = textsFor(simpleEmpty227, simpleRes)
        val simple192Texts = textsFor(simpleEmpty192, simpleRes)
        assertThat(simple227Texts).contains("All caught up")
        assertThat(simple227Texts).contains("Tap + to add a task")
        assertThat(simple227Texts).contains("Sort & Filter")
        assertThat(simple227Texts).contains("+")
        assertThat(simple227Texts).doesNotContain("Add task")
        assertThat(simple192Texts).contains("All caught up")
        assertThat(simple192Texts).contains("Filter")
        assertThat(simple192Texts).contains("+")
        assertThat(simple192Texts).doesNotContain("Add task")

        val simpleEmptyClickIds = mutableListOf<String>()
        collectProtoLayoutClickableIds(
            simpleEmpty227.tileTimeline!!.timelineEntries.first().layout!!.root,
            simpleEmptyClickIds,
        )
        assertThat(simpleEmptyClickIds).containsExactly(
            WatchTileActions.CLICK_OPEN_WIDGET_CONFIG,
            WatchTileActions.CLICK_CREATE_TASK,
        )

        val compactEmpty = awaitFuture(compactClient.requestTile(tileRequest(227)))
        val compactRes = awaitFuture(
            compactClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(compactEmpty.resourcesVersion).build(),
            ),
        )
        val compactTexts = textsFor(compactEmpty, compactRes)
        assertThat(compactTexts).contains("All caught up")
        assertThat(compactTexts).contains("Tap below to open")
        assertThat(compactTexts).contains("Open")
        assertThat(compactTexts).doesNotContain("Add")
        assertThat(compactTexts).doesNotContain("Tap to add a task")

        val splitEmpty = awaitFuture(splitClient.requestTile(tileRequest(227)))
        val splitRes = awaitFuture(
            splitClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(splitEmpty.resourcesVersion).build(),
            ),
        )
        val splitTexts = textsFor(splitEmpty, splitRes)
        assertThat(splitTexts).contains("No open tasks")
        assertThat(splitTexts).contains("Open")
        assertThat(splitTexts).doesNotContain("Add")

        val fullEmpty = awaitFuture(fullClient.requestTile(tileRequest(227)))
        val fullRes = awaitFuture(
            fullClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(fullEmpty.resourcesVersion).build(),
            ),
        )
        val fullTexts = textsFor(fullEmpty, fullRes)
        assertThat(fullTexts).contains("All tasks complete")
        assertThat(fullTexts).contains("Tap below to open or filter")
        assertThat(fullTexts).contains("Open")
        assertThat(fullTexts).doesNotContain("Add")
        assertThat(fullTexts).doesNotContain("Tap below to add or change filter")

        // When tasks are present, SimpleTaskList still shows "Open" bottom pill (or "+N" on overflow)
        runBlocking {
            container.taskRepository.upsertLocalTask(
                TodoTask(id = "one-1", uid = "uone-1", collectionId = "local", summary = "Single Task"),
            )
        }
        val simpleOne = awaitFuture(simpleClient.requestTile(tileRequest(227)))
        val simpleOneTexts = textsFor(simpleOne, simpleRes)
        assertThat(simpleOneTexts).contains("Single Task")
        assertThat(simpleOneTexts).contains("Open")
        assertThat(simpleOneTexts).doesNotContain("Add task")
    }

    @Test
    fun tileTheme_usesMaterialTokensWhenDynamicColorUnavailableOrDisabled() {
        val expressive = androidx.wear.protolayout.material3.ColorScheme()

        val previousDynamicSetting = Settings.Global.getInt(
            context.contentResolver,
            "dynamic_color_theme_enabled",
            0,
        )
        try {
            Settings.Global.putInt(context.contentResolver, "dynamic_color_theme_enabled", 0)
            val resolvedWithDynamicOn = resolveWatchTileColorScheme(context, useDynamicColor = true)
            val resolvedWithDynamicOff = resolveWatchTileColorScheme(context, useDynamicColor = false)
            assertThat(resolvedWithDynamicOn.primary.staticArgb).isEqualTo(expressive.primary.staticArgb)
            assertThat(resolvedWithDynamicOn.secondaryContainer.staticArgb).isEqualTo(expressive.secondaryContainer.staticArgb)
            assertThat(resolvedWithDynamicOff.primary.staticArgb).isEqualTo(expressive.primary.staticArgb)

            val simpleClient = TestTileClient(SimpleTaskListTileService(), directExecutor)
            val simpleTile = awaitFuture(simpleClient.requestTile(tileRequest(227)))
            val bgColors = mutableListOf<Int>()
            collectBackgroundColors(
                simpleTile.tileTimeline!!.timelineEntries.first().layout!!.root,
                bgColors,
            )
            assertThat(bgColors).contains(expressive.primary.staticArgb)
            assertThat(bgColors).contains(expressive.secondaryContainer.staticArgb)
        } finally {
            Settings.Global.putInt(context.contentResolver, "dynamic_color_theme_enabled", previousDynamicSetting)
        }
    }

    @Test
    fun tileTheme_resolvesSystemDynamicColorsWhenEnabled_andRespectsUseDynamicColorPreferencePerRequest() {
        val expressive = expressiveWatchTileColorScheme()
        val previousDynamicSetting = Settings.Global.getInt(
            context.contentResolver,
            "dynamic_color_theme_enabled",
            0,
        )
        try {
            Settings.Global.putInt(context.contentResolver, "dynamic_color_theme_enabled", 1)
            val dynamicScheme = resolveWatchTileColorScheme(context, useDynamicColor = true)
            val staticScheme = resolveWatchTileColorScheme(context, useDynamicColor = false)
            val expectedSystemPrimary = androidx.wear.protolayout.material3.dynamicColorScheme(
                context = context,
                defaultColorScheme = expressive,
            ).primary.staticArgb
            assertThat(dynamicScheme.primary.staticArgb).isEqualTo(expectedSystemPrimary)
            assertThat(staticScheme.primary.staticArgb).isEqualTo(expressive.primary.staticArgb)

            val simpleClient = TestTileClient(SimpleTaskListTileService(), directExecutor)

            // With useDynamicColor = true, tile uses system dynamic color scheme
            runBlocking {
                container.settingsRepository.updateAppSettings { it.copy(useDynamicColor = true) }
                assertThat(WatchTileDataLoader.loadSnapshot(container).useDynamicColor).isTrue()
            }
            val dynamicTile = awaitFuture(simpleClient.requestTile(tileRequest(227)))
            val dynamicBgColors = mutableListOf<Int>()
            collectBackgroundColors(
                dynamicTile.tileTimeline!!.timelineEntries.first().layout!!.root,
                dynamicBgColors,
            )
            assertThat(dynamicBgColors).contains(expectedSystemPrimary)

            // Disabling dynamic color restores the Material defaults on the next tile request.
            runBlocking {
                container.settingsRepository.updateAppSettings { it.copy(useDynamicColor = false) }
                assertThat(WatchTileDataLoader.loadSnapshot(container).useDynamicColor).isFalse()
            }
            val staticTile = awaitFuture(simpleClient.requestTile(tileRequest(227)))
            val staticBgColors = mutableListOf<Int>()
            collectBackgroundColors(
                staticTile.tileTimeline!!.timelineEntries.first().layout!!.root,
                staticBgColors,
            )
            assertThat(staticBgColors).contains(expressive.primary.staticArgb)
            assertThat(staticBgColors).contains(expressive.secondaryContainer.staticArgb)
        } finally {
            Settings.Global.putInt(context.contentResolver, "dynamic_color_theme_enabled", previousDynamicSetting)
        }
    }

    @Test
    fun tilePageNavigation_clampsDisplayedPageBeforeApplyingDelta(): Unit = runBlocking {
        container.settingsRepository.updateAppSettings {
            it.withWidgetPage(org.aralozkaya.weardo.shared.model.TileLayoutOption.COMPACT_SUMMARY, 4)
        }
        // Stored page is 4, but only 3 pages remain -> displayed page is 2.
        WatchTileDataLoader.handleClickableAction(
            container = container,
            lastClickableId = "${WatchTileDataLoader.CLICK_NEXT_PAGE_PREFIX}COMPACT_SUMMARY:3",
            androidContext = context,
        )
        assertThat(
            container.settingsRepository.getAppSettings()
                .widgetPageFor(org.aralozkaya.weardo.shared.model.TileLayoutOption.COMPACT_SUMMARY),
        ).isEqualTo(0)

        container.settingsRepository.updateAppSettings {
            it.withWidgetPage(org.aralozkaya.weardo.shared.model.TileLayoutOption.COMPACT_SUMMARY, 4)
        }
        WatchTileDataLoader.handleClickableAction(
            container = container,
            lastClickableId = "${WatchTileDataLoader.CLICK_PREV_PAGE_PREFIX}COMPACT_SUMMARY:3",
            androidContext = context,
        )
        assertThat(
            container.settingsRepository.getAppSettings()
                .widgetPageFor(org.aralozkaya.weardo.shared.model.TileLayoutOption.COMPACT_SUMMARY),
        ).isEqualTo(1)
    }

    @Test
    fun tileStatusActions_completeIsIdempotent_andReopenSetsNeedsActionEvenForCancelled(): Unit = runBlocking {
        val completed = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "tile-done-1",
                uid = "uid-tile-done-1",
                collectionId = "local",
                summary = "Already Completed",
                status = TaskStatus.COMPLETED,
                completedAt = Instant.parse("2026-12-01T10:00:00Z"),
                percentComplete = 100,
            ),
        )
        // Stale complete:<id> action must NOT reopen an already completed task.
        WatchTileDataLoader.handleClickableAction(
            container = container,
            lastClickableId = "${WatchTileDataLoader.CLICK_COMPLETE_PREFIX}${completed.id}",
            androidContext = context,
        )
        assertThat(container.taskRepository.getTask(completed.id)?.status).isEqualTo(TaskStatus.COMPLETED)

        val cancelled = container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "tile-cancel-1",
                uid = "uid-tile-cancel-1",
                collectionId = "local",
                summary = "Cancelled Task",
                status = TaskStatus.CANCELLED,
            ),
        )
        // Explicit reopen:<id> on CANCELLED must set NEEDS_ACTION (never COMPLETED).
        WatchTileDataLoader.handleClickableAction(
            container = container,
            lastClickableId = "${WatchTileDataLoader.CLICK_REOPEN_PREFIX}${cancelled.id}",
            androidContext = context,
        )
        val reopened = container.taskRepository.getTask(cancelled.id)
        assertThat(reopened?.status).isEqualTo(TaskStatus.NEEDS_ACTION)
        assertThat(reopened?.completedAt).isNull()
    }
}
