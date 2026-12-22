package org.aralozkaya.weardocompanion.feature.watchinstall

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.concurrent.futures.await
import androidx.wear.remote.interactions.RemoteActivityHelper
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.aralozkaya.weardo.shared.sync.WearDataLayerContract
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

data class WatchNode(
    val id: String,
    val displayName: String,
    val isNearby: Boolean,
)

interface WatchInstallClient {
    suspend fun getConnectedWatchNodes(): List<WatchNode>
    suspend fun getNodesWithCapability(capability: String): Set<String>
    suspend fun launchWatchPlayStore(nodeId: String, packageName: String)
}

class PlayServicesWatchInstallClient(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher,
) : WatchInstallClient {
    private val appContext = context.applicationContext

    override suspend fun getConnectedWatchNodes(): List<WatchNode> = withContext(ioDispatcher) {
        Wearable.getNodeClient(appContext).connectedNodes.await().map { node ->
            WatchNode(
                id = node.id,
                displayName = node.displayName,
                isNearby = node.isNearby,
            )
        }
    }

    override suspend fun getNodesWithCapability(capability: String): Set<String> = withContext(ioDispatcher) {
        val info = Wearable.getCapabilityClient(appContext)
            .getCapability(capability, CapabilityClient.FILTER_REACHABLE)
            .await()
        info.nodes.map { it.id }.toSet()
    }

    override suspend fun launchWatchPlayStore(nodeId: String, packageName: String) {
        withContext(ioDispatcher) {
            val helper = RemoteActivityHelper(appContext)
            helper.startRemoteActivity(buildPlayStoreIntent(packageName), nodeId).await()
        }
    }

    companion object {
        const val WATCH_PACKAGE_NAME = "org.aralozkaya.weardo"

        fun buildPlayStoreIntent(packageName: String = WATCH_PACKAGE_NAME): Intent =
            Intent(Intent.ACTION_VIEW)
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .setData(Uri.parse("market://details?id=$packageName"))
    }
}

sealed interface WatchInstallState {
    data object Idle : WatchInstallState
    data object Checking : WatchInstallState
    data object NoWatchConnected : WatchInstallState
    data class AlreadyInstalled(val nodeNames: List<String>) : WatchInstallState
    data class PromptTriggered(
        val targetNodes: List<WatchNode>,
        val restrictionNotice: String,
    ) : WatchInstallState

    data class PromptFailed(
        val targetNodes: List<WatchNode>,
        val errorMessage: String,
        val restrictionNotice: String,
    ) : WatchInstallState

    data class Unavailable(
        val errorMessage: String,
        val restrictionNotice: String = WatchInstallCoordinator.SILENT_INSTALL_RESTRICTION_NOTICE,
    ) : WatchInstallState
}

class WatchInstallCoordinator(
    private val client: WatchInstallClient,
    private val ioDispatcher: CoroutineDispatcher,
    private val watchPackageName: String = PlayServicesWatchInstallClient.WATCH_PACKAGE_NAME,
) {
    private val _state = MutableStateFlow<WatchInstallState>(WatchInstallState.Idle)
    val state: StateFlow<WatchInstallState> = _state.asStateFlow()

    private val checkMutex = Mutex()
    private val autoPromptedNodeIds: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    private val dismissCounter = AtomicInteger(0)

    @Volatile
    private var dismissedInSession = false

    suspend fun checkAndPromptIfNeeded(forcePrompt: Boolean = false): WatchInstallState =
        withContext(ioDispatcher) {
            checkMutex.withLock {
                if (forcePrompt) {
                    dismissedInSession = false
                }
                val dismissEpoch = dismissCounter.get()
                val previousState = _state.value
                _state.value = WatchInstallState.Checking

                try {
                    val connectedNodes = client.getConnectedWatchNodes()
                    if (connectedNodes.isEmpty()) {
                        val state = if (dismissCounter.get() != dismissEpoch || (dismissedInSession && !forcePrompt)) {
                            WatchInstallState.Idle
                        } else {
                            WatchInstallState.NoWatchConnected
                        }
                        _state.value = state
                        return@withLock state
                    }

                    val installedNodeIds = client.getNodesWithCapability(WearDataLayerContract.CAPABILITY_WATCH_INSTALLED)
                    val missingNodes = connectedNodes.filter { it.id !in installedNodeIds }
                    if (missingNodes.isEmpty()) {
                        autoPromptedNodeIds.removeAll(installedNodeIds)
                        dismissedInSession = false
                        val state = WatchInstallState.AlreadyInstalled(
                            nodeNames = connectedNodes.map { it.displayName.ifBlank { it.id } },
                        )
                        _state.value = state
                        return@withLock state
                    }

                    if (dismissCounter.get() != dismissEpoch || (dismissedInSession && !forcePrompt)) {
                        _state.value = WatchInstallState.Idle
                        return@withLock WatchInstallState.Idle
                    }

                    val nodesToPrompt = if (forcePrompt) {
                        missingNodes
                    } else {
                        missingNodes.filter { it.id !in autoPromptedNodeIds }
                    }

                    if (nodesToPrompt.isEmpty()) {
                        val kept = if (previousState is WatchInstallState.PromptTriggered || previousState is WatchInstallState.PromptFailed) {
                            previousState
                        } else {
                            WatchInstallState.PromptTriggered(
                                targetNodes = missingNodes,
                                restrictionNotice = SILENT_INSTALL_RESTRICTION_NOTICE,
                            )
                        }
                        _state.value = kept
                        return@withLock kept
                    }

                    val errors = mutableListOf<String>()
                    val succeeded = mutableListOf<WatchNode>()
                    val failed = mutableListOf<WatchNode>()
                    for (node in nodesToPrompt) {
                        try {
                            client.launchWatchPlayStore(node.id, watchPackageName)
                            autoPromptedNodeIds += node.id
                            succeeded += node
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            failed += node
                            errors += "${node.displayName.ifBlank { node.id }}: ${ex.message ?: ex::class.java.simpleName}"
                        }
                    }

                    if (dismissCounter.get() != dismissEpoch || (dismissedInSession && !forcePrompt)) {
                        _state.value = WatchInstallState.Idle
                        return@withLock WatchInstallState.Idle
                    }

                    val resultState = if (failed.isEmpty()) {
                        WatchInstallState.PromptTriggered(
                            targetNodes = succeeded,
                            restrictionNotice = SILENT_INSTALL_RESTRICTION_NOTICE,
                        )
                    } else {
                        WatchInstallState.PromptFailed(
                            targetNodes = failed,
                            errorMessage = errors.joinToString("; "),
                            restrictionNotice = SILENT_INSTALL_RESTRICTION_NOTICE,
                        )
                    }
                    _state.value = resultState
                    resultState
                } catch (ex: CancellationException) {
                    _state.value = if (dismissCounter.get() != dismissEpoch || (dismissedInSession && !forcePrompt)) {
                        WatchInstallState.Idle
                    } else {
                        previousState
                    }
                    throw ex
                } catch (ex: Exception) {
                    val nextState = if (dismissCounter.get() != dismissEpoch || (dismissedInSession && !forcePrompt)) {
                        WatchInstallState.Idle
                    } else {
                        WatchInstallState.Unavailable(
                            errorMessage = ex.message ?: ex::class.java.simpleName,
                            restrictionNotice = SILENT_INSTALL_RESTRICTION_NOTICE,
                        )
                    }
                    _state.value = nextState
                    nextState
                }
            }
        }

    fun dismissPrompt() {
        dismissCounter.incrementAndGet()
        dismissedInSession = true
        _state.value = WatchInstallState.Idle
    }

    companion object {
        const val SILENT_INSTALL_RESTRICTION_NOTICE =
            "Wear OS platform security prohibits silent background APK installation from a phone companion. " +
                "WearDoCompanion opens the Google Play Store listing on your paired watch so you can confirm installation."
    }
}
