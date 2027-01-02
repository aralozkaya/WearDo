package org.aralozkaya.weardo.e2e.wear.tests

import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.wear.protolayout.DeviceParametersBuilders
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.StateBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.renderer.TileRenderer
import androidx.wear.tiles.testing.TestTileClient
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.runBlocking
import kotlin.math.roundToInt
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.e2e.wear.harness.MergedWearManifestHelper
import org.aralozkaya.weardo.e2e.wear.harness.WearE2eHostRule
import org.aralozkaya.weardo.feature.tiles.CompactSummaryTileService
import org.aralozkaya.weardo.feature.tiles.FullPageTaskListTileService
import org.aralozkaya.weardo.feature.tiles.SimpleTaskListTileService
import org.aralozkaya.weardo.feature.tiles.SplitNextTasksTileService
import org.aralozkaya.weardo.feature.tiles.WatchTileActions
import org.aralozkaya.weardo.feature.tiles.WatchTileDataLoader
import org.aralozkaya.weardo.feature.tiles.expressiveWatchTileColorScheme
import org.aralozkaya.weardo.feature.tiles.resolveWatchTileColorScheme
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

/**
 * F14: `WearDoWatch` Multi-Layout & Full-Page Wear OS Tiles (`T1-F14-01..06`, `T2-F14-01..06`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class F14WatchTilesTest {

    @get:Rule
    val host = WearE2eHostRule()

    private val directExecutor = Executor { runnable -> runnable.run() }

    private fun <T> awaitFuture(future: ListenableFuture<T>): T {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!future.isDone && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        if (!future.isDone) {
            future.cancel(true)
            throw AssertionError("Timed out waiting for tile/resource future after 5000ms")
        }
        return future.get()
    }

    private fun tileRequest(
        widthDp: Int = 227,
        state: StateBuilders.State = StateBuilders.State.Builder().build(),
    ): RequestBuilders.TileRequest {
        val density = host.context.resources.displayMetrics.density
        val deviceParams = DeviceParametersBuilders.DeviceParameters.Builder()
            .setScreenWidthDp(widthDp)
            .setScreenHeightDp(widthDp)
            .setScreenDensity(density)
            .setScreenShape(DeviceParametersBuilders.SCREEN_SHAPE_ROUND)
            .build()
        return RequestBuilders.TileRequest.Builder()
            .setDeviceConfiguration(deviceParams)
            .setCurrentState(state)
            .build()
    }

    private fun collectTileClickableViolations(
        tileName: String,
        parent: FrameLayout,
        widthDp: Int,
    ): List<String> {
        val density = host.context.resources.displayMetrics.density
        val sizePx = (widthDp * density).roundToInt()
        parent.measure(
            View.MeasureSpec.makeMeasureSpec(sizePx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(sizePx, View.MeasureSpec.EXACTLY),
        )
        parent.layout(0, 0, sizePx, sizePx)

        val clickables = mutableListOf<View>()
        collectClickables(parent, clickables)
        assertWithMessage("$tileName clickables").that(clickables).isNotEmpty()
        val violations = mutableListOf<String>()
        for ((idx, view) in clickables.withIndex()) {
            val wDp = view.width / density
            val hDp = view.height / density
            if (wDp < 48f || hDp < 48f) {
                violations += "$tileName clickable[$idx] (${view.javaClass.simpleName}) = ${wDp}dp x ${hDp}dp (< 48dp)"
            }
        }
        return violations
    }

    private fun inflateTile(
        tile: TileBuilders.Tile,
        resources: ResourceBuilders.Resources,
        onLoadAction: (StateBuilders.State) -> Unit = {},
    ): FrameLayout {
        val parent = FrameLayout(host.context)
        val layout = tile.tileTimeline!!.timelineEntries.first().layout!!
        val renderer = TileRenderer.Builder(host.context, directExecutor) { state ->
            onLoadAction(state)
        }.build()
        val view = renderer.inflateAsync(layout, resources, parent).get()
        assertThat(view).isNotNull()
        return parent
    }

    private fun collectTexts(view: View): List<String> {
        val out = mutableListOf<String>()
        if (view is TextView && !view.text.isNullOrBlank()) {
            out += view.text.toString()
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                out += collectTexts(view.getChildAt(i))
            }
        }
        return out
    }

    private fun collectClickables(view: View, out: MutableList<View>) {
        if (view.isClickable) out += view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                collectClickables(view.getChildAt(i), out)
            }
        }
    }

    @Test
    fun t1_f14_01_mergedManifestDeclaresBindTileProviderAndThreeDistinctTileServices() {
        val manifest = MergedWearManifestHelper.parseMergedManifest()
        assertThat(manifest.tileServices).hasSize(4)
        assertThat(manifest.tileServices.map { it.name }).containsExactly(
            "org.aralozkaya.weardo.feature.tiles.CompactSummaryTileService",
            "org.aralozkaya.weardo.feature.tiles.SplitNextTasksTileService",
            "org.aralozkaya.weardo.feature.tiles.FullPageTaskListTileService",
            "org.aralozkaya.weardo.feature.tiles.SimpleTaskListTileService",
        )
        for (svc in manifest.tileServices) {
            assertThat(svc.permission).isEqualTo("com.google.android.wearable.permission.BIND_TILE_PROVIDER")
            assertThat(svc.intentActions).contains("androidx.wear.tiles.action.BIND_TILE_PROVIDER")
            assertThat(svc.metaData).containsKey("androidx.wear.tiles.PREVIEW")
        }
    }

    @Test
    fun t1_f14_02_fullPageTaskListTileRendersFourActiveTasksAndInflatesAt227dp() {
        val now = Instant.now()
        runBlocking {
            listOf(
                TodoTask(id = "fp1", uid = "ufp1", collectionId = "local", summary = "Prepare Demo", priority = 1, due = now.plusSeconds(1800)),
                TodoTask(id = "fp2", uid = "ufp2", collectionId = "local", summary = "Ship Build", priority = 2, due = now.plusSeconds(3600)),
                TodoTask(id = "fp3", uid = "ufp3", collectionId = "local", summary = "Update Notes", priority = 3, due = now.plusSeconds(7200)),
                TodoTask(id = "fp4", uid = "ufp4", collectionId = "local", summary = "Clean Desk", priority = 5, due = now.plusSeconds(10800)),
            ).forEach { host.container.taskRepository.upsertLocalTask(it) }
        }

        val client = TestTileClient(FullPageTaskListTileService(), directExecutor)
        val tile = awaitFuture(client.requestTile(tileRequest(227)))
        val resources = awaitFuture(
            client.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(tile.resourcesVersion).build(),
            ),
        )
        val inflated = inflateTile(tile, resources)
        val texts = collectTexts(inflated)
        assertThat(texts.joinToString(" ")).contains("4 Open Tasks")
        assertThat(texts.joinToString(" ")).contains("Prepare Demo")
        assertThat(texts.joinToString(" ")).contains("Ship Build")
        assertThat(texts.joinToString(" ")).contains("Update Notes")

        val clickables = mutableListOf<View>()
        collectClickables(inflated, clickables)
        assertThat(clickables).isNotEmpty()
    }

    @Test
    fun t1_f14_03_compactSummaryTileRendersUrgentTopTaskInSharedGeometry() {
        val now = Instant.now()
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "exp-1",
                    uid = "u-exp-1",
                    collectionId = "local",
                    summary = "Submit Expense",
                    priority = 1,
                    due = now.plusSeconds(900),
                ),
            )
            host.container.taskRepository.upsertLocalTask(
                TodoTask(
                    id = "later-1",
                    uid = "u-later-1",
                    collectionId = "local",
                    summary = "Later Reading",
                    priority = 5,
                    due = now.plusSeconds(7200),
                ),
            )
        }

        val compactClient = TestTileClient(CompactSummaryTileService(), directExecutor)
        val tile = awaitFuture(compactClient.requestTile(tileRequest(227)))
        val resources = awaitFuture(
            compactClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(tile.resourcesVersion).build(),
            ),
        )
        val inflated = inflateTile(tile, resources)
        val joined = collectTexts(inflated).joinToString(" ")
        assertThat(joined).contains("Submit Expense")
        assertThat(joined).contains("2 open")
        assertThat(joined).contains("urgent")
    }

    @Test
    fun t1_f14_04_splitNextTasksTileRendersDistinctCompactSummaryWithPendingAndCompletedCounts() {
        val now = host.nowInstant
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                TodoTask(id = "s1", uid = "us1", collectionId = "local", summary = "Overdue Bill", priority = 1, due = now.minusSeconds(3600)),
            )
            host.container.taskRepository.upsertLocalTask(
                TodoTask(id = "s2", uid = "us2", collectionId = "local", summary = "Call Mom", priority = 5, due = now.plusSeconds(3600)),
            )
            host.container.taskRepository.upsertLocalTask(
                TodoTask(id = "s3", uid = "us3", collectionId = "local", summary = "Pack Bag", priority = 5, due = now.plusSeconds(7200)),
            )
            host.container.taskRepository.upsertLocalTask(VTodoFixtureFactory.completedTask(uid = "sc1", summary = "Done 1"))
            host.container.taskRepository.upsertLocalTask(VTodoFixtureFactory.completedTask(uid = "sc2", summary = "Done 2"))
        }

        val splitClient = TestTileClient(SplitNextTasksTileService(), directExecutor)
        val tile = awaitFuture(splitClient.requestTile(tileRequest(227)))
        val resources = awaitFuture(
            splitClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(tile.resourcesVersion).build(),
            ),
        )
        val inflated = inflateTile(tile, resources)
        val joined = collectTexts(inflated).joinToString(" ")
        assertThat(joined).contains("3 Open · 2 Done")
        assertThat(joined).contains("Overdue Bill")
        assertThat(joined).contains("Call Mom")
    }

    @Test
    fun t1_f14_05_tileRequestWithLastClickableIdCompletesTakeVitaminsAndRefreshesTile() {
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "vitamins", summary = "Take Vitamins"),
            )
        }

        val client = TestTileClient(FullPageTaskListTileService(), directExecutor)
        val initial = awaitFuture(client.requestTile(tileRequest(227)))
        val resources = awaitFuture(
            client.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(initial.resourcesVersion).build(),
            ),
        )
        val capturedState = AtomicReference<StateBuilders.State?>()
        val inflated = inflateTile(initial, resources) { capturedState.set(it) }
        val clickables = mutableListOf<View>()
        collectClickables(inflated, clickables)
        val loadState = clickables.firstNotNullOfOrNull { view ->
            capturedState.set(null)
            view.performClick()
            capturedState.get()?.takeIf { it.lastClickableId == "${WatchTileDataLoader.CLICK_COMPLETE_PREFIX}vitamins" }
        }
        assertThat(loadState).isNotNull()

        val refreshed = awaitFuture(client.requestTile(tileRequest(227, state = loadState!!)))
        assertThat(refreshed.tileTimeline?.timelineEntries).isNotEmpty()
        val updated = runBlocking { host.container.taskRepository.getTask("vitamins") }
        assertThat(updated?.status).isEqualTo(TaskStatus.COMPLETED)
        assertThat(host.widgetRefresher.refreshCount).isAtLeast(1)
    }

    @Test
    fun t1_f14_06_getResourcesResolvesTileResourceBundle() {
        val client = TestTileClient(FullPageTaskListTileService(), directExecutor)
        val tile = awaitFuture(client.requestTile(tileRequest(227)))
        val resources = awaitFuture(
            client.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(tile.resourcesVersion).build(),
            ),
        )
        assertThat(resources).isNotNull()
        assertThat(resources.version).isEqualTo(tile.resourcesVersion)
    }

    @Test
    fun t2_f14_01_192dpTilesWith200CharTitlesEllipsizeAndInflateCleanly() {
        val longTitle = "VeryLongTileTaskTitle_" + "Z".repeat(178)
        assertThat(longTitle).hasLength(200)
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                TodoTask(id = "long-tile", uid = "u-long-tile", collectionId = "local", summary = longTitle, priority = 1),
            )
        }

        val fullClient = TestTileClient(FullPageTaskListTileService(), directExecutor)
        val compactClient = TestTileClient(CompactSummaryTileService(), directExecutor)
        val splitClient = TestTileClient(SplitNextTasksTileService(), directExecutor)

        val full192 = awaitFuture(fullClient.requestTile(tileRequest(192)))
        val compact192 = awaitFuture(compactClient.requestTile(tileRequest(192)))
        val split192 = awaitFuture(splitClient.requestTile(tileRequest(192)))
        val fullResources = awaitFuture(
            fullClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(full192.resourcesVersion).build(),
            ),
        )
        val compactResources = awaitFuture(
            compactClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(compact192.resourcesVersion).build(),
            ),
        )
        val splitResources = awaitFuture(
            splitClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(split192.resourcesVersion).build(),
            ),
        )

        val fullFrame = inflateTile(full192, fullResources)
        val compactFrame = inflateTile(compact192, compactResources)
        val splitFrame = inflateTile(split192, splitResources)

        val fullTexts = collectTexts(fullFrame)
        val compactTexts = collectTexts(compactFrame)
        val splitTexts = collectTexts(splitFrame)

        assertThat(fullTexts.any { it.endsWith("…") && it.length < 200 }).isTrue()
        assertThat(compactTexts.any { it.endsWith("…") && it.length < 200 }).isTrue()
        assertThat(splitTexts.any { it.endsWith("…") && it.length < 200 }).isTrue()

        val touchTargetViolations = buildList {
            addAll(collectTileClickableViolations("FullPageTaskListTile", fullFrame, 192))
            addAll(collectTileClickableViolations("CompactSummaryTile", compactFrame, 192))
            addAll(collectTileClickableViolations("SplitNextTasksTile", splitFrame, 192))
        }
        assertWithMessage("All Tile clickable touch targets at 192dp must be >= 48dp")
            .that(touchTargetViolations)
            .isEmpty()
    }

    @Test
    fun t2_f14_02_zeroActiveTasksRendersFriendlyEmptyStateAcrossAllTiles() {
        val fullClient = TestTileClient(FullPageTaskListTileService(), directExecutor)
        val compactClient = TestTileClient(CompactSummaryTileService(), directExecutor)
        val splitClient = TestTileClient(SplitNextTasksTileService(), directExecutor)

        val fullTile = awaitFuture(fullClient.requestTile(tileRequest(227)))
        val compactTile = awaitFuture(compactClient.requestTile(tileRequest(227)))
        val splitTile = awaitFuture(splitClient.requestTile(tileRequest(227)))
        val fullResources = awaitFuture(
            fullClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(fullTile.resourcesVersion).build(),
            ),
        )
        val compactResources = awaitFuture(
            compactClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(compactTile.resourcesVersion).build(),
            ),
        )
        val splitResources = awaitFuture(
            splitClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(splitTile.resourcesVersion).build(),
            ),
        )

        assertThat(collectTexts(inflateTile(fullTile, fullResources)).joinToString(" ")).contains("All tasks complete")
        assertThat(collectTexts(inflateTile(compactTile, compactResources)).joinToString(" ")).contains("All caught up")
        assertThat(collectTexts(inflateTile(splitTile, splitResources)).joinToString(" ")).contains("No open tasks")
    }

    @Test
    fun t2_f14_03_fiftyFiveTasksCappedToFiftyWithViewAllAction() {
        runBlocking {
            repeat(55) { i ->
                host.container.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "cap-$i",
                        uid = "ucap-$i",
                        collectionId = "local",
                        summary = "Cap Task $i",
                        due = host.nowInstant.plusSeconds(60L * (i + 1)),
                    ),
                )
            }
        }

        val snapshot = runBlocking { WatchTileDataLoader.loadSnapshot(host.container, host.nowInstant) }
        assertThat(snapshot.openCount).isEqualTo(55)
        assertThat(snapshot.openTasks).hasSize(WatchTileDataLoader.MAX_TILE_TASKS)
        assertThat(snapshot.hasMoreTasks).isTrue()

        val client = TestTileClient(FullPageTaskListTileService(), directExecutor)
        val tile = awaitFuture(client.requestTile(tileRequest(227)))
        val resources = awaitFuture(
            client.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(tile.resourcesVersion).build(),
            ),
        )
        val capturedState = AtomicReference<StateBuilders.State?>()
        val page1Frame = inflateTile(tile, resources) { capturedState.set(it) }
        val texts = collectTexts(page1Frame).joinToString(" ")
        assertThat(texts).contains("Open")
        assertThat(texts).contains("1/19 ›")

        val clickables = mutableListOf<View>()
        collectClickables(page1Frame, clickables)
        val nextPageState = clickables.firstNotNullOfOrNull { view ->
            capturedState.set(null)
            view.performClick()
            capturedState.get()?.takeIf { it.lastClickableId.startsWith(WatchTileDataLoader.CLICK_NEXT_PAGE_PREFIX) }
        }
        assertThat(nextPageState).isNotNull()

        val page2Tile = awaitFuture(client.requestTile(tileRequest(227, state = nextPageState!!)))
        val page2Texts = collectTexts(inflateTile(page2Tile, resources)).joinToString(" ")
        assertThat(page2Texts).contains("2/19 ›")
        assertThat(page2Texts).contains("Cap Task 3")
    }

    @Test
    fun t2_f14_04_staleNonExistentClickableIdIsSafeNoOp() {
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "non_existent", summary = "Stale Target").copy(priority = 1),
            )
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "safe-1", summary = "Unrelated 1"),
            )
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "safe-2", summary = "Unrelated 2"),
            )
        }

        val client = TestTileClient(FullPageTaskListTileService(), directExecutor)
        val initial = awaitFuture(client.requestTile(tileRequest(227)))
        val resources = awaitFuture(
            client.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(initial.resourcesVersion).build(),
            ),
        )
        val capturedState = AtomicReference<StateBuilders.State?>()
        val inflated = inflateTile(initial, resources) { capturedState.set(it) }
        val clickables = mutableListOf<View>()
        collectClickables(inflated, clickables)
        val staleCompleteState = clickables.firstNotNullOfOrNull { view ->
            capturedState.set(null)
            view.performClick()
            capturedState.get()?.takeIf { it.lastClickableId == "${WatchTileDataLoader.CLICK_COMPLETE_PREFIX}non_existent" }
        }
        assertThat(staleCompleteState).isNotNull()

        // Remove "non_existent" before Tile receives the stale click state
        runBlocking {
            host.container.taskRepository.deleteLocalTask("non_existent")
        }

        val tile = awaitFuture(client.requestTile(tileRequest(227, state = staleCompleteState!!)))
        assertThat(tile.tileTimeline?.timelineEntries).isNotEmpty()

        assertThat(host.widgetRefresher.refreshCount).isEqualTo(0)
        assertThat(runBlocking { host.container.taskRepository.getTask("safe-1")?.status }).isEqualTo(TaskStatus.NEEDS_ACTION)
        assertThat(runBlocking { host.container.taskRepository.getTask("safe-2")?.status }).isEqualTo(TaskStatus.NEEDS_ACTION)
    }

    @Test
    fun t2_f14_05_allFiveOverdueTasksRenderAccurateCountsWithoutNanOrNegative() {
        val pastDue = Instant.now().minusSeconds(3600)
        runBlocking {
            repeat(5) { i ->
                host.container.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = "ov-$i",
                        uid = "uov-$i",
                        collectionId = "local",
                        summary = "Overdue $i",
                        priority = 1,
                        due = pastDue,
                    ),
                )
            }
        }

        val compactClient = TestTileClient(CompactSummaryTileService(), directExecutor)
        val tile = awaitFuture(compactClient.requestTile(tileRequest(227)))
        val resources = awaitFuture(
            compactClient.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion(tile.resourcesVersion).build(),
            ),
        )
        val joined = collectTexts(inflateTile(tile, resources)).joinToString(" ")
        assertThat(joined).contains("5 open")
        assertThat(joined).contains("5 overdue")
        assertThat(joined).doesNotContain("NaN")
    }

    @Test
    fun t2_f14_06_resourcesRequestWithMismatchedVersionReturnsValidResourcesSafely() {
        val client = TestTileClient(CompactSummaryTileService(), directExecutor)
        val resources = awaitFuture(
            client.requestTileResourcesAsync(
                RequestBuilders.ResourcesRequest.Builder().setVersion("mismatched-v999").build(),
            ),
        )
        assertThat(resources).isNotNull()
    }

    @Test
    fun r1_emptyState_omitsAddTaskButtonOnSimpleTileAndUsesOpenOnAllOtherTiles() {
        val simpleClient = TestTileClient(SimpleTaskListTileService(), directExecutor)
        val compactClient = TestTileClient(CompactSummaryTileService(), directExecutor)
        val splitClient = TestTileClient(SplitNextTasksTileService(), directExecutor)
        val fullClient = TestTileClient(FullPageTaskListTileService(), directExecutor)

        fun renderTexts(client: TestTileClient<*>, widthDp: Int = 227): Pair<TileBuilders.Tile, List<String>> {
            val tile = awaitFuture(client.requestTile(tileRequest(widthDp)))
            val resources = awaitFuture(
                client.requestTileResourcesAsync(
                    RequestBuilders.ResourcesRequest.Builder().setVersion(tile.resourcesVersion).build(),
                ),
            )
            return tile to collectTexts(inflateTile(tile, resources))
        }

        val (simpleEmpty227, simple227Texts) = renderTexts(simpleClient, 227)
        val (_, simple192Texts) = renderTexts(simpleClient, 192)
        assertThat(simple227Texts).contains("Sort & Filter")
        assertThat(simple227Texts).contains("+")
        assertThat(simple227Texts).doesNotContain("Add task")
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

        val (_, compactTexts) = renderTexts(compactClient)
        assertThat(compactTexts).contains("All caught up")
        assertThat(compactTexts).contains("Open")
        assertThat(compactTexts).doesNotContain("Add")

        val (_, splitTexts) = renderTexts(splitClient)
        assertThat(splitTexts).contains("No open tasks")
        assertThat(splitTexts).contains("Open")
        assertThat(splitTexts).doesNotContain("Add")

        val (_, fullTexts) = renderTexts(fullClient)
        assertThat(fullTexts).contains("All tasks complete")
        assertThat(fullTexts).contains("Open")
        assertThat(fullTexts).doesNotContain("Add")

        // When a task exists, SimpleTaskList shows "Open" bottom pill (not "Add task")
        runBlocking {
            host.container.taskRepository.upsertLocalTask(
                VTodoFixtureFactory.minimalTask(uid = "r1-task-1", summary = "Active Tile Task"),
            )
        }
        val (_, simplePopulatedTexts) = renderTexts(simpleClient, 227)
        assertThat(simplePopulatedTexts).contains("Active Tile Task")
        assertThat(simplePopulatedTexts).contains("Open")
        assertThat(simplePopulatedTexts).doesNotContain("Add task")
    }

    @Test
    fun r2_watchTiles_useMaterialTokensAndHonorDynamicColor() {
        val expressive = androidx.wear.protolayout.material3.ColorScheme()
        assertThat(expressiveWatchTileColorScheme().primary.staticArgb).isEqualTo(expressive.primary.staticArgb)

        val previousDynamicSetting = Settings.Global.getInt(
            host.context.contentResolver,
            "dynamic_color_theme_enabled",
            0,
        )
        try {
            Settings.Global.putInt(host.context.contentResolver, "dynamic_color_theme_enabled", 0)
            val fallbackScheme = resolveWatchTileColorScheme(host.context, useDynamicColor = true)
            assertThat(fallbackScheme.primary.staticArgb).isEqualTo(expressive.primary.staticArgb)

            val tileClients = listOf(
                TestTileClient(CompactSummaryTileService(), directExecutor),
                TestTileClient(SplitNextTasksTileService(), directExecutor),
                TestTileClient(FullPageTaskListTileService(), directExecutor),
                TestTileClient(SimpleTaskListTileService(), directExecutor),
            )
            for (client in tileClients) {
                val tile = awaitFuture(client.requestTile(tileRequest(227)))
                val bgColors = mutableListOf<Int>()
                collectBackgroundColors(tile.tileTimeline!!.timelineEntries.first().layout!!.root, bgColors)
                val materialBackgrounds = listOf(
                    expressive.primary, expressive.secondary, expressive.primaryContainer,
                    expressive.secondaryContainer, expressive.surfaceContainer, expressive.surfaceContainerLow,
                    expressive.surfaceContainerHigh, expressive.background, expressive.tertiaryContainer,
                ).map { it.staticArgb }
                assertThat(bgColors - materialBackgrounds.toSet()).isEmpty()
            }

            Settings.Global.putInt(host.context.contentResolver, "dynamic_color_theme_enabled", 1)
            val expectedDynamicPrimary = androidx.wear.protolayout.material3.dynamicColorScheme(
                context = host.context,
                defaultColorScheme = expressive,
            ).primary.staticArgb

            val simpleClient = TestTileClient(SimpleTaskListTileService(), directExecutor)
            runBlocking {
                host.container.settingsRepository.updateAppSettings { it.copy(useDynamicColor = true) }
            }
            val dynamicTile = awaitFuture(simpleClient.requestTile(tileRequest(227)))
            val dynamicBg = mutableListOf<Int>()
            collectBackgroundColors(dynamicTile.tileTimeline!!.timelineEntries.first().layout!!.root, dynamicBg)
            assertThat(dynamicBg).contains(expectedDynamicPrimary)

            runBlocking {
                host.container.settingsRepository.updateAppSettings { it.copy(useDynamicColor = false) }
            }
            val staticTile = awaitFuture(simpleClient.requestTile(tileRequest(227)))
            val staticBg = mutableListOf<Int>()
            collectBackgroundColors(staticTile.tileTimeline!!.timelineEntries.first().layout!!.root, staticBg)
            assertThat(staticBg).contains(expressive.primary.staticArgb)
            assertThat(staticBg).contains(expressive.secondaryContainer.staticArgb)
        } finally {
            Settings.Global.putInt(host.context.contentResolver, "dynamic_color_theme_enabled", previousDynamicSetting)
        }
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
}
