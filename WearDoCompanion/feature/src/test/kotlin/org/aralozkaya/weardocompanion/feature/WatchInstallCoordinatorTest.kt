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
    fun installedWatchRespondingWithoutStaticCapabilityNeverOpensStore() = runBlocking {
        val client = object : WatchInstallClient {
            override suspend fun getConnectedWatchNodes() = listOf(WatchNode("one", "Watch", true))
            override suspend fun getNodesWithCapability(capability: String) = emptySet<String>()
            override suspend fun respondsToPing(nodeId: String) = nodeId == "one"
            override suspend fun launchWatchPlayStore(nodeId: String, packageName: String) =
                error("Store should stay closed")
        }
        val coordinator = WatchInstallCoordinator(client, Dispatchers.Unconfined)
        for (manual in listOf(false, true)) {
            assertThat(coordinator.checkAndPromptIfNeeded(forcePrompt = manual))
                .isEqualTo(WatchInstallState.AlreadyInstalled(listOf("Watch")))
        }
    }

    @Test
    fun missingCapabilityRequiresExplicitUserAction() {
        val testDispatcher = UnconfinedTestDispatcher()
        runTest(testDispatcher) {
            val client = FakeWatchInstallClient().apply {
                connectedNodes = listOf(WatchNode("node-1", "Pixel Watch 3", isNearby = true))
                installedNodeIds = emptySet()
            }
            val coordinator = WatchInstallCoordinator(client, testDispatcher)

            val first = coordinator.checkAndPromptIfNeeded(forcePrompt = false)
            assertThat(first).isEqualTo(WatchInstallState.Idle)
            coordinator.checkAndPromptIfNeeded(forcePrompt = false)
            assertThat(client.launchedPackages).isEmpty()

            // Explicit user forcePrompt re-triggers
            coordinator.checkAndPromptIfNeeded(forcePrompt = true)
            assertThat(client.launchedPackages).containsExactly("node-1" to "org.aralozkaya.weardo")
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

            val state = coordinator.checkAndPromptIfNeeded(forcePrompt = true)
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
            val partialState = partialCoord.checkAndPromptIfNeeded(forcePrompt = true)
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
            assertThat(okCoord.checkAndPromptIfNeeded(forcePrompt = true))
                .isInstanceOf(WatchInstallState.PromptTriggered::class.java)
            okCoord.dismissPrompt()
            assertThat(okCoord.checkAndPromptIfNeeded(forcePrompt = false)).isEqualTo(WatchInstallState.Idle)
            assertThat(okCoord.checkAndPromptIfNeeded(forcePrompt = true))
                .isInstanceOf(WatchInstallState.PromptTriggered::class.java)
            assertThat(okClient.launchedPackages).hasSize(2)
        }
    }

    @Test
    fun concurrentAutoChecksNeverLaunchPlayStore() = runBlocking {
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

        assertThat(launchCount.get()).isEqualTo(0)
        assertThat(results.all { it == WatchInstallState.Idle }).isTrue()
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
    fun dismissDuringExplicitPromptAndLaterCapabilityLossStaySilent() = runBlocking {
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

        val job = async(Dispatchers.IO) { coordinator.checkAndPromptIfNeeded(forcePrompt = true) }
        launchEntered.await()
        coordinator.dismissPrompt()
        allowLaunchComplete.complete(Unit)

        val outcome = job.await()
        assertThat(outcome).isEqualTo(WatchInstallState.Idle)
        assertThat(coordinator.state.value).isEqualTo(WatchInstallState.Idle)

        installed = setOf("node-1")
        assertThat(coordinator.checkAndPromptIfNeeded(forcePrompt = false))
            .isEqualTo(WatchInstallState.AlreadyInstalled(listOf("Pixel Watch")))

        installed = emptySet()
        val reprompt = coordinator.checkAndPromptIfNeeded(forcePrompt = false)
        assertThat(reprompt).isEqualTo(WatchInstallState.Idle)
        assertThat(launchCount.get()).isEqualTo(1)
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

        val first = coordinator.checkAndPromptIfNeeded(forcePrompt = true)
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
