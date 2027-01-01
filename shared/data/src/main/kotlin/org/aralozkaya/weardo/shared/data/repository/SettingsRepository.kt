package org.aralozkaya.weardo.shared.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.aralozkaya.weardo.shared.data.db.DirectoryDao
import org.aralozkaya.weardo.shared.data.db.toDomain
import org.aralozkaya.weardo.shared.data.db.toEntity
import org.aralozkaya.weardo.shared.data.repository.DataStoreRetryUtils.updateDataWithMoveRetry
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardo.shared.model.CalDavCredentials
import org.aralozkaya.weardo.shared.model.CalDavDirectory
import org.aralozkaya.weardo.shared.model.CalDavUrlUtils
import org.aralozkaya.weardo.shared.model.ComplicationOption
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.TaskValidation
import org.aralozkaya.weardo.shared.model.ThemeMode
import org.aralozkaya.weardo.shared.model.TileLayoutOption
import org.aralozkaya.weardo.shared.model.WidgetTaskFilter

interface CredentialStore {
    suspend fun getCredentials(): CalDavCredentials?
    suspend fun saveCredentials(credentials: CalDavCredentials)
    suspend fun clearCredentials()
    fun observeCredentials(): Flow<CalDavCredentials?>
}

// Room caches one DirectoryDao per database. Share the account switch lock with outbox writers.
internal class AccountWrites private constructor() {
    val mutex = Mutex()
    val relayMutex = Mutex()
    val remoteWrites = java.util.concurrent.atomic.AtomicInteger()
    @Volatile var generation = 0L

    // Keep the original owner across dispatcher changes, network suspension and Room transactions.
    private class Owner(val gate: AccountWrites, val generation: Long) :
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Owner>
    }

    suspend fun <T> scoped(block: suspend () -> T): T {
        val owner = mutex.withLock { Owner(this, generation) }
        return withContext(owner) { block() }
    }

    suspend fun <T> read(block: suspend () -> T): T {
        // Unscoped observers should see the committed account even when queued during a switch.
        val owner = coroutineContext[Owner]
        return if (owner?.gate === this) write(block) else mutex.withLock { block() }
    }

    suspend fun <T> write(block: suspend () -> T): T {
        val expected = coroutineContext[Owner]?.takeIf { it.gate === this }?.generation ?: generation
        return mutex.withLock {
            check(expected == generation) { "Sync account changed. Please retry the task change." }
            block()
        }
    }

    companion object {
        private val gates = java.util.WeakHashMap<DirectoryDao, AccountWrites>()
        fun forDao(dao: DirectoryDao): AccountWrites = synchronized(gates) {
            gates.getOrPut(dao) { AccountWrites() }
        }
    }
}

class InMemoryCredentialStore(initial: CalDavCredentials? = null) : CredentialStore {
    private val state = MutableStateFlow(initial)

    override suspend fun getCredentials(): CalDavCredentials? = state.value

    override suspend fun saveCredentials(credentials: CalDavCredentials) {
        state.value = credentials
    }

    override suspend fun clearCredentials() {
        state.value = null
    }

    override fun observeCredentials(): Flow<CalDavCredentials?> = state.asStateFlow()
}

@Serializable
data class PendingCollectionMove(
    val oldUrl: String,
    val newUrl: String,
    val moveId: String = "",
)

interface SettingsRepository {
    suspend fun withRelayConsent(config: SyncConfig, publish: suspend () -> Unit) {
        if (config.relayFallbackEnabled && config == getSyncConfig() && pendingRelayWithdrawal() == null) publish()
    }
    suspend fun pendingRelayWithdrawal(): String? = null
    suspend fun confirmRelayWithdrawal(token: String) {}
    suspend fun <T> withRemoteWrite(block: suspend () -> T): T = block()
    suspend fun <T> withAccountScope(block: suspend () -> T): T = block()
    fun observeSyncConfig(): Flow<SyncConfig>
    suspend fun getSyncConfig(): SyncConfig
    suspend fun updateSyncConfig(transform: (SyncConfig) -> SyncConfig)
    suspend fun commitCollectionMove(
        oldUrl: String,
        newUrl: String,
        canApply: (SyncConfig) -> Boolean,
        transform: (SyncConfig) -> SyncConfig,
        moveId: String = java.util.UUID.randomUUID().toString(),
    ): SyncConfig? {
        var committed: SyncConfig? = null
        updateSyncConfig { current ->
            if (canApply(current)) {
                transform(current).also { committed = it }
            } else {
                current
            }
        }
        return committed
    }
    suspend fun getPendingCollectionMoves(): List<PendingCollectionMove> = emptyList()
    suspend fun clearPendingCollectionMove(oldUrl: String, newUrl: String) {}
    suspend fun clearPendingCollectionMoves(moves: List<PendingCollectionMove>) {
        for (move in moves) {
            clearPendingCollectionMove(move.oldUrl, move.newUrl)
        }
    }
    suspend fun getRedirectedCollectionUrls(): Set<String> = emptySet()
    suspend fun confirmRedirectedCollections(urls: Collection<String>) {}
    suspend fun getDefaultCollectionUrl(): String? = null
    fun observeAppSettings(): Flow<AppSettings>
    suspend fun getAppSettings(): AppSettings
    suspend fun updateAppSettings(transform: (AppSettings) -> AppSettings)
    fun observeDirectories(): Flow<List<CalDavDirectory>>
    suspend fun saveDirectories(directories: List<CalDavDirectory>)
    suspend fun saveDirectoriesFor(
        config: SyncConfig,
        directories: List<CalDavDirectory>,
        appliedMoveIds: Collection<String> = emptyList(),
    ): Boolean {
        if (getSyncConfig() != config) return false
        saveDirectories(directories)
        return true
    }
}

class DataStoreSettingsRepository(
    private val preferencesDataStore: DataStore<Preferences>,
    private val credentialStore: CredentialStore,
    private val directoryDao: DirectoryDao,
    private val ioDispatcher: CoroutineDispatcher,
) : SettingsRepository {

    private val accountWrites = AccountWrites.forDao(directoryDao)
    private val writeMutex = accountWrites.mutex
    private val json = Json { ignoreUnknownKeys = true }

    private object Keys {
        val syncMode = stringPreferencesKey("sync_mode")
        val serverUrl = stringPreferencesKey("sync_server_url")
        val username = stringPreferencesKey("sync_username")
        val selectedCollections = stringSetPreferencesKey("sync_selected_collections")
        val pendingCollectionMoves = stringPreferencesKey("sync_pending_collection_moves")
        val redirectedCollections = stringSetPreferencesKey("sync_redirected_collections")
        val defaultCollection = stringPreferencesKey("sync_default_collection")
        val periodicIntervalMinutes = intPreferencesKey("sync_periodic_interval_minutes")
        val periodicSyncEnabled = booleanPreferencesKey("sync_periodic_enabled")
        val relayWithdrawal = stringPreferencesKey("sync_relay_withdrawal")
        val relayFallbackEnabled = booleanPreferencesKey("sync_relay_fallback_enabled")
        val directoriesInvalidationPending = booleanPreferencesKey("sync_directories_invalidation_pending")

        val themeMode = stringPreferencesKey("app_theme_mode")
        val useDynamicColor = booleanPreferencesKey("app_use_dynamic_color")
        val showCompletedTasks = booleanPreferencesKey("app_show_completed_tasks")
        val listFilter = stringPreferencesKey("app_list_filter")
        val listCategory = stringPreferencesKey("app_list_category")
        val sortOrder = stringPreferencesKey("app_sort_order")
        val defaultPriority = intPreferencesKey("app_default_priority")
        val defaultReminderMinutes = intPreferencesKey("app_default_reminder_minutes")
        val compactWatchCards = booleanPreferencesKey("app_compact_watch_cards")
        val hapticsEnabled = booleanPreferencesKey("app_haptics_enabled")
        val defaultTileLayout = stringPreferencesKey("app_default_tile_layout")
        val defaultComplicationOption = stringPreferencesKey("app_default_complication_option")
        val compactTileFilter = stringPreferencesKey("widget_filter_compact")
        val splitTileFilter = stringPreferencesKey("widget_filter_split")
        val fullTileFilter = stringPreferencesKey("widget_filter_full")
        val compactTilePage = intPreferencesKey("widget_page_compact")
        val splitTilePage = intPreferencesKey("widget_page_split")
        val fullTilePage = intPreferencesKey("widget_page_full")
        val simpleListTileFilter = stringPreferencesKey("widget_filter_simple_list")
        val simpleListTilePage = intPreferencesKey("widget_page_simple_list")
        val compactTileSortOrder = stringPreferencesKey("widget_sort_compact")
        val splitTileSortOrder = stringPreferencesKey("widget_sort_split")
        val fullTileSortOrder = stringPreferencesKey("widget_sort_full")
        val simpleListTileSortOrder = stringPreferencesKey("widget_sort_simple_list")
        val onboardingCompleted = booleanPreferencesKey("app_onboarding_completed")
    }

    override fun observeSyncConfig(): Flow<SyncConfig> =
        merge(
            preferencesDataStore.data.map { Unit },
            credentialStore.observeCredentials().map { Unit },
        )
            .conflate()
            .map { readConsistentSyncConfig() }
            .distinctUntilChanged()
            .flowOn(ioDispatcher)

    override suspend fun getSyncConfig(): SyncConfig = withContext(ioDispatcher) {
        readConsistentSyncConfig()
    }

    // Cancellation may remove the last queued CREATE before the PUT returns. Keep its owner
    // until the acknowledgement or cleanup tombstone is durable, without locking out local edits.
    override suspend fun <T> withRemoteWrite(block: suspend () -> T): T {
        accountWrites.write { accountWrites.remoteWrites.incrementAndGet() }
        return try {
            block()
        } finally {
            accountWrites.remoteWrites.decrementAndGet()
        }
    }

    override suspend fun <T> withAccountScope(block: suspend () -> T): T = accountWrites.scoped(block)

    private suspend fun readConsistentSyncConfig(): SyncConfig =
        accountWrites.read {
            decodeSyncConfig(
                prefs = preferencesDataStore.data.first(),
                credentials = credentialStore.getCredentials(),
            )
        }

    override suspend fun pendingRelayWithdrawal(): String? =
        preferencesDataStore.data.first()[Keys.relayWithdrawal]

    override suspend fun confirmRelayWithdrawal(token: String) {
        withContext(ioDispatcher) {
            accountWrites.relayMutex.withLock {
                preferencesDataStore.updateDataWithMoveRetry { prefs ->
                    if (prefs[Keys.relayWithdrawal] == token) {
                        prefs.toMutablePreferences().apply { remove(Keys.relayWithdrawal) }
                    } else prefs
                }
            }
        }
    }

    // Publication can suspend on Play Services. Serialize consent changes with it without
    // holding the Room writer gate while waiting for the transport.
    override suspend fun withRelayConsent(config: SyncConfig, publish: suspend () -> Unit) {
        accountWrites.relayMutex.withLock {
            val allowed = withContext(ioDispatcher) {
                writeMutex.withLock {
                    val prefs = preferencesDataStore.data.first()
                    val current = decodeSyncConfig(prefs, credentialStore.getCredentials())
                    config.relayFallbackEnabled &&
                        current == config &&
                        prefs[Keys.relayWithdrawal] == null
                }
            }
            if (allowed) publish()
        }
    }

    override suspend fun updateSyncConfig(transform: (SyncConfig) -> SyncConfig) {
        accountWrites.relayMutex.withLock { commitSyncConfig(transform) }
    }

    override suspend fun commitCollectionMove(
        oldUrl: String,
        newUrl: String,
        canApply: (SyncConfig) -> Boolean,
        transform: (SyncConfig) -> SyncConfig,
        moveId: String,
    ): SyncConfig? = accountWrites.relayMutex.withLock {
        withContext(ioDispatcher) {
            accountWrites.write {
                val previousPrefs = preferencesDataStore.data.first()
                val previousCredentials = credentialStore.getCredentials()
                val current = decodeSyncConfig(previousPrefs, previousCredentials)
                if (!canApply(current)) return@write null
                val next = transform(current)
                val effectiveMoveId = moveId.ifBlank { java.util.UUID.randomUUID().toString() }
                val existingMoves = decodePendingCollectionMoves(previousPrefs)
                val incomingToOld = existingMoves.any { it.newUrl == oldUrl }
                val hasExistingFromOld = existingMoves.any { it.oldUrl == oldUrl }
                val shouldAddDirect = oldUrl != newUrl && !(hasExistingFromOld && incomingToOld)
                val composedExisting = existingMoves.mapNotNull { existing ->
                    when {
                        existing.oldUrl == oldUrl && shouldAddDirect -> null
                        existing.newUrl == oldUrl -> if (existing.oldUrl == newUrl) {
                            null
                        } else {
                            existing.copy(newUrl = newUrl, moveId = java.util.UUID.randomUUID().toString())
                        }
                        else -> existing
                    }
                }
                val updatedMoves = if (shouldAddDirect) {
                    (composedExisting + PendingCollectionMove(oldUrl = oldUrl, newUrl = newUrl, moveId = effectiveMoveId))
                        .distinctBy { it.oldUrl to it.newUrl }
                } else {
                    composedExisting.distinctBy { it.oldUrl to it.newUrl }
                }
                val encodedMoves = json.encodeToString(updatedMoves)
                val unconfirmedRedirected = previousPrefs[Keys.redirectedCollections] ?: emptySet()
                val updatedRedirected = if (oldUrl != newUrl) {
                    unconfirmedRedirected - oldUrl + newUrl
                } else {
                    unconfirmedRedirected
                }
                val serverUrl = current.serverUrl.trim()
                fun belongsToConfiguredOrigin(url: String): Boolean =
                    if (serverUrl.isEmpty()) true else CalDavUrlUtils.isSameOrigin(serverUrl, url)

                val currentTargets = if (current.selectedCollectionUrls.isNotEmpty()) {
                    current.selectedCollectionUrls.filter(::belongsToConfiguredOrigin).distinct()
                } else if (previousPrefs[Keys.directoriesInvalidationPending] == true) {
                    emptyList()
                } else {
                    val cachedVTodo = directoryDao.getDirectories()
                        .filter { it.supportsVTodo && belongsToConfiguredOrigin(it.url) }
                        .sortedWith(CalDavUrlUtils.compareDirectories({ it.displayName }, { it.url }))
                        .map { it.url }
                    if (existingMoves.isEmpty()) {
                        cachedVTodo.distinct()
                    } else {
                        val moveIds = existingMoves.mapNotNull { it.moveId.takeIf { id -> id.isNotBlank() } }.distinct()
                        val directoryAppliedIds = if (moveIds.isEmpty()) {
                            emptySet()
                        } else {
                            directoryDao.getDirectoryAppliedMoveIds(moveIds).toSet()
                        }
                        val pendingByOld = existingMoves
                            .filter {
                                belongsToConfiguredOrigin(it.newUrl) &&
                                    (it.moveId.isBlank() || it.moveId !in directoryAppliedIds)
                            }
                            .associate { it.oldUrl to it.newUrl }
                        cachedVTodo.map { pendingByOld[it] ?: it }.distinct()
                    }
                }
                val storedDefault = previousPrefs[Keys.defaultCollection]
                val previousDefault = storedDefault
                    ?.takeIf { it in currentTargets || it in unconfirmedRedirected }
                    ?: currentTargets.firstOrNull()
                val updatedDefault = if (oldUrl != newUrl && previousDefault == oldUrl) {
                    newUrl
                } else {
                    previousDefault
                }
                commitSyncConfigLocked(
                    previousPrefs = previousPrefs,
                    previousCredentials = previousCredentials,
                    current = current,
                    transform = { next },
                    extraPrefs = { prefs ->
                        prefs[Keys.pendingCollectionMoves] = encodedMoves
                        if (updatedRedirected.isEmpty()) {
                            prefs.remove(Keys.redirectedCollections)
                        } else {
                            prefs[Keys.redirectedCollections] = updatedRedirected
                        }
                        if (updatedDefault != null) {
                            prefs[Keys.defaultCollection] = updatedDefault
                        } else {
                            prefs.remove(Keys.defaultCollection)
                        }
                    },
                )
                decodeSyncConfig(preferencesDataStore.data.first(), credentialStore.getCredentials())
            }
        }
    }

    override suspend fun getPendingCollectionMoves(): List<PendingCollectionMove> =
        withContext(ioDispatcher) {
            accountWrites.read {
                decodePendingCollectionMoves(preferencesDataStore.data.first())
            }
        }

    override suspend fun clearPendingCollectionMove(oldUrl: String, newUrl: String) =
        clearPendingCollectionMoves(listOf(PendingCollectionMove(oldUrl, newUrl)))

    override suspend fun clearPendingCollectionMoves(moves: List<PendingCollectionMove>) {
        if (moves.isEmpty()) return
        accountWrites.relayMutex.withLock {
            withContext(ioDispatcher) {
                accountWrites.write {
                    preferencesDataStore.updateDataWithMoveRetry { prefs ->
                        val remaining = decodePendingCollectionMoves(prefs)
                            .filterNot { existing ->
                                moves.any { target ->
                                    existing.oldUrl == target.oldUrl &&
                                        existing.newUrl == target.newUrl &&
                                        (target.moveId.isBlank() || existing.moveId == target.moveId)
                                }
                            }
                        prefs.toMutablePreferences().apply {
                            if (remaining.isEmpty()) {
                                remove(Keys.pendingCollectionMoves)
                            } else {
                                this[Keys.pendingCollectionMoves] = json.encodeToString(remaining)
                            }
                        }
                    }
                }
            }
        }
    }

    override suspend fun getRedirectedCollectionUrls(): Set<String> =
        withContext(ioDispatcher) {
            accountWrites.read {
                preferencesDataStore.data.first()[Keys.redirectedCollections] ?: emptySet()
            }
        }

    override suspend fun getDefaultCollectionUrl(): String? =
        withContext(ioDispatcher) {
            accountWrites.read {
                preferencesDataStore.data.first()[Keys.defaultCollection]
            }
        }

    override suspend fun confirmRedirectedCollections(urls: Collection<String>) {
        val toConfirm = urls.toSet()
        if (toConfirm.isEmpty()) return
        accountWrites.relayMutex.withLock {
            withContext(ioDispatcher) {
                accountWrites.write {
                    preferencesDataStore.updateDataWithMoveRetry { prefs ->
                        val remaining = (prefs[Keys.redirectedCollections] ?: emptySet()) - toConfirm
                        val currentDefault = prefs[Keys.defaultCollection]
                        val selected = prefs[Keys.selectedCollections] ?: emptySet()
                        prefs.toMutablePreferences().apply {
                            if (remaining.isEmpty()) {
                                remove(Keys.redirectedCollections)
                            } else {
                                this[Keys.redirectedCollections] = remaining
                            }
                            if (currentDefault != null &&
                                currentDefault !in remaining &&
                                selected.isNotEmpty() &&
                                currentDefault !in selected
                            ) {
                                remove(Keys.defaultCollection)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun decodePendingCollectionMoves(prefs: Preferences): List<PendingCollectionMove> {
        val raw = prefs[Keys.pendingCollectionMoves] ?: return emptyList()
        return runCatching { json.decodeFromString<List<PendingCollectionMove>>(raw) }.getOrDefault(emptyList())
    }

    private suspend fun commitSyncConfig(transform: (SyncConfig) -> SyncConfig) {
        withContext(ioDispatcher) {
            writeMutex.withLock {
                val previousPrefs = preferencesDataStore.data.first()
                val previousCredentials = credentialStore.getCredentials()
                val current = decodeSyncConfig(previousPrefs, previousCredentials)
                commitSyncConfigLocked(previousPrefs, previousCredentials, current, transform)
            }
        }
    }

    private suspend fun commitSyncConfigLocked(
        previousPrefs: Preferences,
        previousCredentials: CalDavCredentials?,
        current: SyncConfig,
        transform: (SyncConfig) -> SyncConfig,
        extraPrefs: ((MutablePreferences) -> Unit)? = null,
    ) {
                val rawUpdated = transform(current)
                val normalized = rawUpdated.copy(
                    serverUrl = rawUpdated.serverUrl.trim(),
                    periodicIntervalMinutes = rawUpdated.periodicIntervalMinutes.coerceAtLeast(15),
                )
                val targetCredentials = if (normalized.serverUrl.isBlank() ||
                    (normalized.username.isBlank() && normalized.password.isBlank())
                ) {
                    null
                } else {
                    CalDavCredentials(
                        username = normalized.username,
                        password = normalized.password,
                        serverUrl = normalized.serverUrl.takeIf { it.isNotBlank() },
                    )
                }
                val accountChanged = current.serverUrl != normalized.serverUrl ||
                    current.username != normalized.username ||
                    (current.mode != normalized.mode &&
                        (current.mode == SyncMode.DIRECT_CALDAV || normalized.mode == SyncMode.DIRECT_CALDAV))
                // Do not reassign queued work (including local creates) to a replacement account.
                if (accountChanged && current.mode == SyncMode.DIRECT_CALDAV && current.serverUrl.isNotBlank()) {
                    check(accountWrites.remoteWrites.get() == 0 && !directoryDao.hasPendingMutations()) {
                        "Sync pending changes or resolve conflicts before switching CalDAV accounts."
                    }
                    // Discard only replaceable server cache before exposing the next account.
                    directoryDao.clearSyncedCalDavCache()
                }
                val credentialsChanged = targetCredentials != previousCredentials

                if (credentialsChanged) {
                    applyCredentials(targetCredentials)
                }

                val wasInvalidationPending = previousPrefs[Keys.directoriesInvalidationPending] == true
                try {
                    preferencesDataStore.updateDataWithMoveRetry { prefs ->
                        prefs.toMutablePreferences().apply {
                            this[Keys.syncMode] = normalized.mode.name
                            this[Keys.serverUrl] = normalized.serverUrl
                            this[Keys.username] = normalized.username
                            this[Keys.selectedCollections] = normalized.selectedCollectionUrls.toSet()
                            this[Keys.periodicIntervalMinutes] = normalized.periodicIntervalMinutes
                            this[Keys.periodicSyncEnabled] = normalized.periodicSyncEnabled
                            this[Keys.relayFallbackEnabled] = normalized.relayFallbackEnabled
                            // Persist opt-out with the settings change. An older cleanup must never
                            // acknowledge a later opt-out after sharing has been enabled again.
                            if (normalized.relayFallbackEnabled && normalized.mode != SyncMode.DIRECT_CALDAV) {
                                remove(Keys.relayWithdrawal)
                            } else if (current.relayFallbackEnabled && current.mode != SyncMode.DIRECT_CALDAV) {
                                this[Keys.relayWithdrawal] = java.util.UUID.randomUUID().toString()
                            }
                            if (accountChanged) {
                                this[Keys.directoriesInvalidationPending] = true
                                remove(Keys.pendingCollectionMoves)
                                remove(Keys.redirectedCollections)
                                remove(Keys.defaultCollection)
                            } else if (extraPrefs == null && normalized.selectedCollectionUrls.isNotEmpty()) {
                                val currentDefault = this[Keys.defaultCollection]
                                val unconfirmedRedirected = this[Keys.redirectedCollections] ?: emptySet()
                                if (currentDefault != null &&
                                    currentDefault !in normalized.selectedCollectionUrls &&
                                    currentDefault !in unconfirmedRedirected
                                ) {
                                    remove(Keys.defaultCollection)
                                }
                            }
                            extraPrefs?.invoke(this)
                        }
                    }
                    if (accountChanged || current.mode != normalized.mode) accountWrites.generation++
                } catch (t: Throwable) {
                    if (credentialsChanged) {
                        withContext(NonCancellable) {
                            try {
                                applyCredentials(previousCredentials)
                            } catch (rollbackEx: Throwable) {
                                t.addSuppressed(rollbackEx)
                            }
                        }
                    }
                    throw t
                }

                // Post-commit directory invalidation MUST NOT roll back credentials after prefs committed.
                // Leaving directoriesInvalidationPending=true hides stale directories and retries on next write.
                if (accountChanged || wasInvalidationPending) {
                    directoryDao.deleteAll()
                    preferencesDataStore.updateDataWithMoveRetry { prefs ->
                        prefs.toMutablePreferences().apply {
                            this[Keys.directoriesInvalidationPending] = false
                        }
                    }
                }
    }

    private suspend fun applyCredentials(credentials: CalDavCredentials?) {
        if (credentials == null) {
            credentialStore.clearCredentials()
        } else {
            credentialStore.saveCredentials(credentials)
        }
    }

    override fun observeAppSettings(): Flow<AppSettings> =
        preferencesDataStore.data
            .map(::decodeAppSettings)
            .distinctUntilChanged()
            .flowOn(ioDispatcher)

    override suspend fun getAppSettings(): AppSettings = withContext(ioDispatcher) {
        observeAppSettings().first()
    }

    override suspend fun updateAppSettings(transform: (AppSettings) -> AppSettings) {
        withContext(ioDispatcher) {
            writeMutex.withLock {
                preferencesDataStore.updateDataWithMoveRetry { prefs ->
                    val current = decodeAppSettings(prefs)
                    val updated = transform(current)
                    prefs.toMutablePreferences().apply {
                        this[Keys.themeMode] = updated.themeMode.name
                        this[Keys.useDynamicColor] = updated.useDynamicColor
                        this[Keys.showCompletedTasks] = updated.showCompletedTasks
                        this[Keys.sortOrder] = updated.sortOrder.name
                        updated.listFilter?.let { this[Keys.listFilter] = it.name } ?: remove(Keys.listFilter)
                        updated.listCategory?.let { this[Keys.listCategory] = it } ?: remove(Keys.listCategory)
                        this[Keys.defaultPriority] = TaskValidation.clampPriority(updated.defaultPriority)
                        this[Keys.defaultReminderMinutes] = updated.defaultReminderMinutes.coerceAtLeast(0)
                        this[Keys.compactWatchCards] = updated.compactWatchCards
                        this[Keys.hapticsEnabled] = updated.hapticsEnabled
                        this[Keys.defaultTileLayout] = updated.defaultTileLayout.name
                        this[Keys.defaultComplicationOption] = updated.defaultComplicationOption.name
                        this[Keys.compactTileFilter] = updated.compactTileFilter.name
                        this[Keys.splitTileFilter] = updated.splitTileFilter.name
                        this[Keys.fullTileFilter] = updated.fullTileFilter.name
                        this[Keys.compactTilePage] = updated.compactTilePage.coerceAtLeast(0)
                        this[Keys.splitTilePage] = updated.splitTilePage.coerceAtLeast(0)
                        this[Keys.fullTilePage] = updated.fullTilePage.coerceAtLeast(0)
                        this[Keys.simpleListTileFilter] = updated.simpleListTileFilter.name
                        this[Keys.simpleListTilePage] = updated.simpleListTilePage.coerceAtLeast(0)
                        if (updated.compactTileSortOrder != null) {
                            this[Keys.compactTileSortOrder] = updated.compactTileSortOrder!!.name
                        } else {
                            remove(Keys.compactTileSortOrder)
                        }
                        if (updated.splitTileSortOrder != null) {
                            this[Keys.splitTileSortOrder] = updated.splitTileSortOrder!!.name
                        } else {
                            remove(Keys.splitTileSortOrder)
                        }
                        if (updated.fullTileSortOrder != null) {
                            this[Keys.fullTileSortOrder] = updated.fullTileSortOrder!!.name
                        } else {
                            remove(Keys.fullTileSortOrder)
                        }
                        if (updated.simpleListTileSortOrder != null) {
                            this[Keys.simpleListTileSortOrder] = updated.simpleListTileSortOrder!!.name
                        } else {
                            remove(Keys.simpleListTileSortOrder)
                        }
                        this[Keys.onboardingCompleted] = updated.onboardingCompleted
                    }
                }
            }
        }
    }

    private fun decodeSyncConfig(
        prefs: Preferences,
        credentials: CalDavCredentials?,
    ): SyncConfig {
        val prefsServerUrl = prefs[Keys.serverUrl] ?: ""
        val prefsUsername = prefs[Keys.username] ?: ""
        val serverMatches = prefsServerUrl.isNotBlank() && credentials?.serverUrl?.trim() == prefsServerUrl.trim()
        val userMatches = credentials?.username == prefsUsername
        val usableCredentials = if (serverMatches && userMatches) credentials else null
        return SyncConfig(
            mode = prefs[Keys.syncMode]?.let { runCatching { SyncMode.valueOf(it) }.getOrNull() }
                ?: SyncMode.LOCAL_ONLY,
            serverUrl = prefsServerUrl,
            username = usableCredentials?.username ?: prefsUsername,
            password = usableCredentials?.password ?: "",
            selectedCollectionUrls = prefs[Keys.selectedCollections]?.toList()?.sorted() ?: emptyList(),
            periodicIntervalMinutes = (prefs[Keys.periodicIntervalMinutes] ?: 30).coerceAtLeast(15),
            periodicSyncEnabled = prefs[Keys.periodicSyncEnabled] ?: true,
            relayFallbackEnabled = prefs[Keys.relayFallbackEnabled] ?: false,
        )
    }

    private fun decodeAppSettings(prefs: Preferences): AppSettings = AppSettings(
        themeMode = prefs[Keys.themeMode]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() }
            ?: ThemeMode.SYSTEM,
        useDynamicColor = prefs[Keys.useDynamicColor] ?: true,
        showCompletedTasks = prefs[Keys.showCompletedTasks] ?: true,
        listFilter = prefs[Keys.listFilter]?.let { runCatching { WidgetTaskFilter.valueOf(it) }.getOrNull() },
        listCategory = prefs[Keys.listCategory],
        sortOrder = prefs[Keys.sortOrder]?.let { runCatching { TaskSortOrder.valueOf(it) }.getOrNull() }
            ?: TaskSortOrder.DUE_DATE,
        defaultPriority = TaskValidation.clampPriority(prefs[Keys.defaultPriority] ?: 0),
        defaultReminderMinutes = (prefs[Keys.defaultReminderMinutes] ?: 15).coerceAtLeast(0),
        compactWatchCards = prefs[Keys.compactWatchCards] ?: false,
        hapticsEnabled = prefs[Keys.hapticsEnabled] ?: true,
        defaultTileLayout = prefs[Keys.defaultTileLayout]?.let {
            runCatching { TileLayoutOption.valueOf(it) }.getOrNull()
        } ?: TileLayoutOption.COMPACT_SUMMARY,
        defaultComplicationOption = prefs[Keys.defaultComplicationOption]?.let {
            runCatching { ComplicationOption.valueOf(it) }.getOrNull()
        } ?: ComplicationOption.NEXT_DUE_TASK,
        compactTileFilter = prefs[Keys.compactTileFilter]?.let {
            runCatching { WidgetTaskFilter.valueOf(it) }.getOrNull()
        } ?: WidgetTaskFilter.OPEN,
        splitTileFilter = prefs[Keys.splitTileFilter]?.let {
            runCatching { WidgetTaskFilter.valueOf(it) }.getOrNull()
        } ?: WidgetTaskFilter.OPEN,
        fullTileFilter = prefs[Keys.fullTileFilter]?.let {
            runCatching { WidgetTaskFilter.valueOf(it) }.getOrNull()
        } ?: WidgetTaskFilter.OPEN,
        compactTilePage = (prefs[Keys.compactTilePage] ?: 0).coerceAtLeast(0),
        splitTilePage = (prefs[Keys.splitTilePage] ?: 0).coerceAtLeast(0),
        fullTilePage = (prefs[Keys.fullTilePage] ?: 0).coerceAtLeast(0),
        simpleListTileFilter = prefs[Keys.simpleListTileFilter]?.let {
            runCatching { WidgetTaskFilter.valueOf(it) }.getOrNull()
        } ?: WidgetTaskFilter.OPEN,
        simpleListTilePage = (prefs[Keys.simpleListTilePage] ?: 0).coerceAtLeast(0),
        compactTileSortOrder = prefs[Keys.compactTileSortOrder]?.let {
            runCatching { TaskSortOrder.valueOf(it) }.getOrNull()
        },
        splitTileSortOrder = prefs[Keys.splitTileSortOrder]?.let {
            runCatching { TaskSortOrder.valueOf(it) }.getOrNull()
        },
        fullTileSortOrder = prefs[Keys.fullTileSortOrder]?.let {
            runCatching { TaskSortOrder.valueOf(it) }.getOrNull()
        },
        simpleListTileSortOrder = prefs[Keys.simpleListTileSortOrder]?.let {
            runCatching { TaskSortOrder.valueOf(it) }.getOrNull()
        },
        onboardingCompleted = prefs[Keys.onboardingCompleted] ?: false,
    )

    override fun observeDirectories(): Flow<List<CalDavDirectory>> =
        combine(
            directoryDao.observeDirectories(),
            preferencesDataStore.data.map { it[Keys.directoriesInvalidationPending] == true }.distinctUntilChanged(),
        ) { rows, invalidationPending ->
            if (invalidationPending) emptyList() else rows.map { it.toDomain() }
        }
            .distinctUntilChanged()
            .flowOn(ioDispatcher)

    override suspend fun saveDirectories(directories: List<CalDavDirectory>) {
        replaceDirectories(directories, null)
    }

    override suspend fun saveDirectoriesFor(
        config: SyncConfig,
        directories: List<CalDavDirectory>,
        appliedMoveIds: Collection<String>,
    ): Boolean = replaceDirectories(directories, config, appliedMoveIds)

    private suspend fun replaceDirectories(
        directories: List<CalDavDirectory>,
        expected: SyncConfig?,
        appliedMoveIds: Collection<String> = emptyList(),
    ): Boolean {
        return withContext(ioDispatcher) {
            accountWrites.write {
                if (expected != null && decodeSyncConfig(
                        preferencesDataStore.data.first(), credentialStore.getCredentials(),
                    ) != expected
                ) return@write false
                val moveIds = appliedMoveIds.filter { it.isNotBlank() }.distinct()
                directoryDao.replaceAllAndMarkMoves(directories.map { it.toEntity() }, moveIds)
                preferencesDataStore.updateDataWithMoveRetry { prefs ->
                    prefs.toMutablePreferences().apply {
                        this[Keys.directoriesInvalidationPending] = false
                    }
                }
                true
            }
        }
    }
}
