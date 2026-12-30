package org.aralozkaya.weardocompanion.feature

import android.content.Intent
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Status
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import org.aralozkaya.weardo.shared.sync.WearDataLayerContract
import org.aralozkaya.weardocompanion.feature.watchinstall.PlayServicesWatchInstallClient
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallClient
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallCoordinator
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallState
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchNode
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class WatchInstallCoordinatorTest {

    @Test
    fun watchMissingCapability_triggersPlayStorePromptOnceAutomatically_andExposesSilentInstallNotice() {
        val testDispatcher = UnconfinedTestDispatcher()
        runTest(testDispatcher) {
            val client = FakeWatchInstallClient().apply {
                connectedNodes = listOf(WatchNode("node-1", "Pixel Watch 3", isNearby = true))
                installedNodeIds = emptySet()
            }
            val coordinator = WatchInstallCoordinator(client, testDispatcher)

            val first = coordinator.checkAndPromptIfNeeded(forcePrompt = false)
            assertThat(first).isInstanceOf(WatchInstallState.PromptTriggered::class.java)
            val triggered = first as WatchInstallState.PromptTriggered
            assertThat(triggered.targetNodes.map { it.id }).containsExactly("node-1")
            assertThat(triggered.restrictionNotice).contains("prohibits silent background APK installation")
            assertThat(client.launchedPackages).containsExactly("node-1" to "org.aralozkaya.weardo")

            // Second automatic launch check does not spam the watch
            coordinator.checkAndPromptIfNeeded(forcePrompt = false)
            assertThat(client.launchedPackages).hasSize(1)

            // Explicit user forcePrompt re-triggers
            coordinator.checkAndPromptIfNeeded(forcePrompt = true)
            assertThat(client.launchedPackages).hasSize(2)
        }
    }

    @Test
    fun watchAlreadyHasCapability_reportsAlreadyInstalledWithoutPrompting() {
        val testDispatcher = UnconfinedTestDispatcher()
        runTest(testDispatcher) {
            val client = FakeWatchInstallClient().apply {
                connectedNodes = listOf(WatchNode("node-1", "Pixel Watch 3", isNearby = true))
                installedNodeIds = setOf("node-1")
            }
            val coordinator = WatchInstallCoordinator(client, testDispatcher)

            val state = coordinator.checkAndPromptIfNeeded(forcePrompt = false)
            assertThat(state).isEqualTo(WatchInstallState.AlreadyInstalled(listOf("Pixel Watch 3")))
            assertThat(client.launchedPackages).isEmpty()
        }
    }

    @Test
    fun remoteLaunchFailure_surfacesPromptFailedGracefully() {
        val testDispatcher = UnconfinedTestDispatcher()
        runTest(testDispatcher) {
            val client = FakeWatchInstallClient().apply {
                connectedNodes = listOf(WatchNode("node-2", "Watch", isNearby = false))
                installedNodeIds = emptySet()
                throwOnLaunch = IllegalStateException("Play Store unavailable")
            }
            val coordinator = WatchInstallCoordinator(client, testDispatcher)

            val state = coordinator.checkAndPromptIfNeeded(forcePrompt = false)
            assertThat(state).isInstanceOf(WatchInstallState.PromptFailed::class.java)
            val failed = state as WatchInstallState.PromptFailed
            assertThat(failed.errorMessage).contains("Play Store unavailable")
            assertThat(failed.restrictionNotice).contains("Google Play Store")
        }
    }

    @Test
    fun buildPlayStoreIntent_targetsWearDoPackageWithViewAndBrowsable() {
        val intent = PlayServicesWatchInstallClient.buildPlayStoreIntent("org.aralozkaya.weardo")
        assertThat(intent.action).isEqualTo(Intent.ACTION_VIEW)
        assertThat(intent.categories).contains(Intent.CATEGORY_BROWSABLE)
        assertThat(intent.dataString).isEqualTo("market://details?id=org.aralozkaya.weardo")
        assertThat(WearDataLayerContract.CAPABILITY_WATCH_INSTALLED).isEqualTo("wear_do_watch_installed")
    }

    @Test
    fun dismissPrompt_keepsIdleOnSubsequentOnStart_andPartialFailureReportsOnlyFailedNodes() {
        val testDispatcher = UnconfinedTestDispatcher()
        runTest(testDispatcher) {
            val w1 = WatchNode("w1", "Pixel Watch", isNearby = true)
            val w2 = WatchNode("w2", "Watch 2", isNearby = true)
            val partialClient = object : WatchInstallClient {
                val launched = mutableListOf<String>()
                override suspend fun getConnectedWatchNodes(): List<WatchNode> = listOf(w1, w2)
                override suspend fun getNodesWithCapability(capability: String): Set<String> = emptySet()
                override suspend fun launchWatchPlayStore(nodeId: String, packageName: String) {
                    if (nodeId == "w2") throw IllegalStateException("Simulated failure on w2")
                    launched += nodeId
                }
            }
            val partialCoord = WatchInstallCoordinator(partialClient, testDispatcher)
            val partialState = partialCoord.checkAndPromptIfNeeded(forcePrompt = false)
            assertThat(partialState).isInstanceOf(WatchInstallState.PromptFailed::class.java)
            val failed = partialState as WatchInstallState.PromptFailed
            assertThat(failed.targetNodes).containsExactly(w2)

            // Dismissing PromptFailed stays Idle on subsequent ON_START (forcePrompt = false)
            partialCoord.dismissPrompt()
            assertThat(partialCoord.state.value).isEqualTo(WatchInstallState.Idle)
            val afterOnStart = partialCoord.checkAndPromptIfNeeded(forcePrompt = false)
            assertThat(afterOnStart).isEqualTo(WatchInstallState.Idle)
            assertThat(partialCoord.state.value).isEqualTo(WatchInstallState.Idle)

            // Dismissing PromptTriggered also stays Idle on subsequent ON_START; forcePrompt = true re-prompts
            val okClient = FakeWatchInstallClient().apply {
                connectedNodes = listOf(w1)
            }
            val okCoord = WatchInstallCoordinator(okClient, testDispatcher)
            assertThat(okCoord.checkAndPromptIfNeeded(forcePrompt = false))
                .isInstanceOf(WatchInstallState.PromptTriggered::class.java)
            okCoord.dismissPrompt()
            assertThat(okCoord.checkAndPromptIfNeeded(forcePrompt = false)).isEqualTo(WatchInstallState.Idle)
            assertThat(okCoord.checkAndPromptIfNeeded(forcePrompt = true))
                .isInstanceOf(WatchInstallState.PromptTriggered::class.java)
            assertThat(okClient.launchedPackages).hasSize(2)
        }
    }

    @Test
    fun concurrentAutoChecks_launchPlayStoreOnlyOncePerNode() = runBlocking {
        val launchCount = AtomicInteger(0)
        val slowClient = object : WatchInstallClient {
            override suspend fun getConnectedWatchNodes(): List<WatchNode> =
                listOf(WatchNode("node-concurrent", "Pixel Watch 3", isNearby = true))

            override suspend fun getNodesWithCapability(capability: String): Set<String> = emptySet()

            override suspend fun launchWatchPlayStore(nodeId: String, packageName: String) {
                delay(120)
                launchCount.incrementAndGet()
            }
        }
        val coordinator = WatchInstallCoordinator(slowClient, Dispatchers.IO)

        val first = async(Dispatchers.IO) { coordinator.checkAndPromptIfNeeded(forcePrompt = false) }
        val second = async(Dispatchers.IO) { coordinator.checkAndPromptIfNeeded(forcePrompt = false) }
        val results = awaitAll(first, second)

        assertThat(launchCount.get()).isEqualTo(1)
        assertThat(results.all { it is WatchInstallState.PromptTriggered }).isTrue()
    }

    @Test
    fun cancelledCheck_restoresPreviousStateInsteadOfStickingInChecking() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val blockingClient = object : WatchInstallClient {
            override suspend fun getConnectedWatchNodes(): List<WatchNode> {
                started.complete(Unit)
                gate.await()
                return listOf(WatchNode("node-1", "Pixel Watch", isNearby = true))
            }

            override suspend fun getNodesWithCapability(capability: String): Set<String> = emptySet()
            override suspend fun launchWatchPlayStore(nodeId: String, packageName: String) = Unit
        }
        val coordinator = WatchInstallCoordinator(blockingClient, Dispatchers.IO)

        val job = launch(Dispatchers.IO) {
            coordinator.checkAndPromptIfNeeded(forcePrompt = false)
        }
        started.await()
        assertThat(coordinator.state.value).isEqualTo(WatchInstallState.Checking)
        job.cancel()
        job.join()

        assertThat(coordinator.state.value).isEqualTo(WatchInstallState.Idle)
    }

    @Test
    fun dismissDuringInFlightAutoCheck_keepsIdle_andAlreadyInstalledPrunesAutoPromptCache() = runBlocking {
        val launchEntered = CompletableDeferred<Unit>()
        val allowLaunchComplete = CompletableDeferred<Unit>()
        var installed = emptySet<String>()
        val launchCount = AtomicInteger(0)

        val client = object : WatchInstallClient {
            override suspend fun getConnectedWatchNodes(): List<WatchNode> =
                listOf(WatchNode("node-1", "Pixel Watch", isNearby = true))

            override suspend fun getNodesWithCapability(capability: String): Set<String> = installed

            override suspend fun launchWatchPlayStore(nodeId: String, packageName: String) {
                launchCount.incrementAndGet()
                launchEntered.complete(Unit)
                allowLaunchComplete.await()
            }
        }
        val coordinator = WatchInstallCoordinator(client, Dispatchers.IO)

        val job = async(Dispatchers.IO) { coordinator.checkAndPromptIfNeeded(forcePrompt = false) }
        launchEntered.await()
        coordinator.dismissPrompt()
        allowLaunchComplete.complete(Unit)

        val outcome = job.await()
        assertThat(outcome).isEqualTo(WatchInstallState.Idle)
        assertThat(coordinator.state.value).isEqualTo(WatchInstallState.Idle)

        // When watch reports installed, autoPromptedNodeIds is pruned so a later uninstall re-prompts automatically
        installed = setOf("node-1")
        assertThat(coordinator.checkAndPromptIfNeeded(forcePrompt = false))
            .isEqualTo(WatchInstallState.AlreadyInstalled(listOf("Pixel Watch")))

        installed = emptySet()
        val reprompt = coordinator.checkAndPromptIfNeeded(forcePrompt = false)
        assertThat(reprompt).isInstanceOf(WatchInstallState.PromptTriggered::class.java)
        assertThat(launchCount.get()).isEqualTo(2)
    }

    @Test
    fun partialInstall_prunesInstalledWatchFromAutoPromptCache_evenWhileAnotherWatchRemainsUninstalled(): Unit =
        runBlocking {
            val watchA = WatchNode("node-a", "Watch A", isNearby = true)
            val watchB = WatchNode("node-b", "Watch B", isNearby = true)
            var installed = emptySet<String>()
            val prompted = mutableListOf<String>()
            val client = object : WatchInstallClient {
                override suspend fun getConnectedWatchNodes(): List<WatchNode> = listOf(watchA, watchB)
                override suspend fun getNodesWithCapability(capability: String): Set<String> = installed
                override suspend fun launchWatchPlayStore(nodeId: String, packageName: String) {
                    prompted += nodeId
                }
            }
            val coordinator = WatchInstallCoordinator(client, Dispatchers.IO)

            // Both A and B lack the app -> both prompted once
            coordinator.checkAndPromptIfNeeded(forcePrompt = false)
            assertThat(prompted).containsExactly("node-a", "node-b")
            prompted.clear()

            // A installs while B stays uninstalled -> A must be pruned from autoPromptedNodeIds
            installed = setOf("node-a")
            coordinator.checkAndPromptIfNeeded(forcePrompt = false)
            assertThat(prompted).isEmpty()

            // A later uninstalls while B is still uninstalled -> A must be auto-prompted again, B stays cached
            installed = emptySet()
            coordinator.checkAndPromptIfNeeded(forcePrompt = false)
            assertThat(prompted).containsExactly("node-a")
        }

    @Test
    fun clientApiException_transitionsOutOfCheckingToUnavailable_andRecoversOnRetry() = runBlocking {
        var shouldThrowOnNodes = true
        var shouldThrowOnCapability = false
        val client = object : WatchInstallClient {
            override suspend fun getConnectedWatchNodes(): List<WatchNode> {
                if (shouldThrowOnNodes) throw ApiException(Status.RESULT_INTERNAL_ERROR)
                return listOf(WatchNode("node-1", "Pixel Watch 3", isNearby = true))
            }

            override suspend fun getNodesWithCapability(capability: String): Set<String> {
                if (shouldThrowOnCapability) throw ApiException(Status.RESULT_CANCELED)
                return emptySet()
            }

            override suspend fun launchWatchPlayStore(nodeId: String, packageName: String) = Unit
        }

        val coordinator = WatchInstallCoordinator(client, Dispatchers.IO)

        val first = coordinator.checkAndPromptIfNeeded(forcePrompt = false)
        assertThat(first).isInstanceOf(WatchInstallState.Unavailable::class.java)
        assertThat(coordinator.state.value).isEqualTo(first)
        assertThat(coordinator.state.value).isNotEqualTo(WatchInstallState.Checking)

        shouldThrowOnNodes = false
        shouldThrowOnCapability = true
        val second = coordinator.checkAndPromptIfNeeded(forcePrompt = true)
        assertThat(second).isInstanceOf(WatchInstallState.Unavailable::class.java)
        assertThat(coordinator.state.value).isEqualTo(second)

        shouldThrowOnCapability = false
        val recovered = coordinator.checkAndPromptIfNeeded(forcePrompt = true)
        assertThat(recovered).isInstanceOf(WatchInstallState.PromptTriggered::class.java)
        assertThat(coordinator.state.value).isEqualTo(recovered)
    }
}
