package org.aralozkaya.weardo.shared.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.aralozkaya.weardo.shared.data.db.WearDoDatabase
import org.aralozkaya.weardo.shared.data.repository.CredentialStore
import org.aralozkaya.weardo.shared.data.repository.DataStoreSettingsRepository
import org.aralozkaya.weardo.shared.data.repository.InMemoryCredentialStore
import org.aralozkaya.weardo.shared.data.repository.TinkCredentialStore
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardo.shared.model.CalDavCredentials
import org.aralozkaya.weardo.shared.model.CalDavDirectory
import org.aralozkaya.weardo.shared.model.ComplicationOption
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.ThemeMode
import org.aralozkaya.weardo.shared.model.WidgetTaskFilter
import org.aralozkaya.weardo.shared.model.TileLayoutOption
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class SettingsRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var database: WearDoDatabase
    private lateinit var credentialStore: InMemoryCredentialStore
    private lateinit var repository: DataStoreSettingsRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, WearDoDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val dataStore = PreferenceDataStoreFactory.create(
            scope = TestScope(testDispatcher),
            produceFile = { File(tempFolder.newFolder(), "settings.preferences_pb") },
        )
        credentialStore = InMemoryCredentialStore()
        repository = DataStoreSettingsRepository(
            preferencesDataStore = dataStore,
            credentialStore = credentialStore,
            directoryDao = database.directoryDao(),
            ioDispatcher = testDispatcher,
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun taskListPreferencesSurviveReopeningDataStore() = runBlocking {
        val file = File(tempFolder.newFolder(), "list.preferences_pb")
        suspend fun withReopenedStore(block: suspend (DataStoreSettingsRepository) -> Unit) {
            val job = SupervisorJob()
            try {
                val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) { file }
                block(DataStoreSettingsRepository(store, credentialStore, database.directoryDao(), Dispatchers.IO))
            } finally {
                job.cancelAndJoin()
            }
        }
        withReopenedStore { repo ->
            repo.updateAppSettings {
                it.copy(listFilter = WidgetTaskFilter.DUE_TODAY, listCategory = "Work", sortOrder = TaskSortOrder.SUMMARY)
            }
        }
        withReopenedStore { repo ->
            val saved = repo.getAppSettings()
            assertThat(saved.listFilter).isEqualTo(WidgetTaskFilter.DUE_TODAY)
            assertThat(saved.listCategory).isEqualTo("Work")
            assertThat(saved.sortOrder).isEqualTo(TaskSortOrder.SUMMARY)
            repo.updateAppSettings { it.copy(listCategory = null) }
        }
        withReopenedStore { repo ->
            assertThat(repo.getAppSettings().listCategory).isNull()
        }
    }

    @Test
    fun syncConfig_andAppSettings_andDirectories_roundTrip() = runTest(testDispatcher) {
        repository.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = "https://cloud.example.com/remote.php/dav",
                username = "alice",
                password = "app-password-secret",
                selectedCollectionUrls = listOf("https://cloud.example.com/remote.php/dav/calendars/alice/tasks/"),
                periodicIntervalMinutes = 60,
                relayFallbackEnabled = false,
            )
        }

        val syncConfig = repository.observeSyncConfig().first()
        assertThat(syncConfig.mode).isEqualTo(SyncMode.DIRECT_CALDAV)
        assertThat(syncConfig.username).isEqualTo("alice")
        assertThat(syncConfig.password).isEqualTo("app-password-secret")
        assertThat(syncConfig.periodicIntervalMinutes).isEqualTo(60)
        assertThat(syncConfig.relayFallbackEnabled).isFalse()
        assertThat(credentialStore.getCredentials()?.password).isEqualTo("app-password-secret")

        repository.updateAppSettings {
            it.copy(
                themeMode = ThemeMode.DARK,
                useDynamicColor = false,
                showCompletedTasks = false,
                sortOrder = TaskSortOrder.PRIORITY,
                listFilter = WidgetTaskFilter.HIGH_PRIORITY,
                listCategory = "Work",
                defaultPriority = 3,
                defaultReminderMinutes = 30,
                compactWatchCards = true,
                hapticsEnabled = false,
                defaultTileLayout = TileLayoutOption.FULL_PAGE_TASK_LIST,
                defaultComplicationOption = ComplicationOption.COMPLETION_PROGRESS,
            )
        }

        val appSettings = repository.observeAppSettings().first()
        assertThat(appSettings.themeMode).isEqualTo(ThemeMode.DARK)
        assertThat(appSettings.sortOrder).isEqualTo(TaskSortOrder.PRIORITY)
        assertThat(appSettings.listFilter).isEqualTo(WidgetTaskFilter.HIGH_PRIORITY)
        assertThat(appSettings.listCategory).isEqualTo("Work")
        assertThat(appSettings.defaultTileLayout).isEqualTo(TileLayoutOption.FULL_PAGE_TASK_LIST)
        assertThat(appSettings.defaultComplicationOption).isEqualTo(ComplicationOption.COMPLETION_PROGRESS)

        val dirs = listOf(
            CalDavDirectory(
                url = "https://cloud.example.com/remote.php/dav/calendars/alice/tasks/",
                displayName = "Tasks",
                supportedComponents = setOf("VTODO"),
                ctag = "ctag-1",
                syncToken = "sync-1",
                supportsVTodo = true,
            ),
        )
        repository.saveDirectories(dirs)
        assertThat(repository.observeDirectories().first()).isEqualTo(dirs)

        val replacementDirs = listOf(
            CalDavDirectory(
                url = "https://cloud.example.com/remote.php/dav/calendars/alice/work/",
                displayName = "Work",
                supportedComponents = setOf("VTODO"),
                ctag = "ctag-2",
                syncToken = "sync-2",
                supportsVTodo = true,
            ),
        )
        repository.saveDirectories(replacementDirs)
        assertThat(repository.observeDirectories().first()).isEqualTo(replacementDirs)

        repository.saveDirectories(emptyList())
        assertThat(repository.observeDirectories().first()).isEmpty()
    }

    @Test
    fun concurrentAppSettingsAndSyncConfigUpdates_withActiveReaders_preserveAllUpdatesWithoutFailure() = runBlocking {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val concurrentDataStore = PreferenceDataStoreFactory.create(
                scope = dsScope,
                produceFile = { File(tempFolder.newFolder(), "weardo_settings.preferences_pb") },
            )
            val concurrentRepo = DataStoreSettingsRepository(
                preferencesDataStore = concurrentDataStore,
                credentialStore = InMemoryCredentialStore(),
                directoryDao = database.directoryDao(),
                ioDispatcher = Dispatchers.IO,
            )

            val startGate = CompletableDeferred<Unit>()
            val stopReaders = AtomicBoolean(false)

            withTimeout(30_000) {
                val readerJobs = List(4) { readerIndex ->
                    launch(Dispatchers.IO) {
                        startGate.await()
                        while (!stopReaders.get()) {
                            when (readerIndex % 2) {
                                0 -> concurrentRepo.getAppSettings()
                                else -> concurrentRepo.observeAppSettings().first()
                            }
                            concurrentRepo.getSyncConfig()
                        }
                    }
                }

                val appWriterJobs = List(20) { index ->
                    async(Dispatchers.IO) {
                        startGate.await()
                        concurrentRepo.updateAppSettings { current ->
                            current.copy(
                                defaultReminderMinutes = current.defaultReminderMinutes + 1,
                                compactWatchCards = if (index == 5) true else current.compactWatchCards,
                                hapticsEnabled = if (index == 10) false else current.hapticsEnabled,
                                showCompletedTasks = if (index == 15) false else current.showCompletedTasks,
                            )
                        }
                    }
                }

                val syncWriterJobs = List(6) { index ->
                    async(Dispatchers.IO) {
                        startGate.await()
                        concurrentRepo.updateSyncConfig { current ->
                            current.copy(
                                periodicIntervalMinutes = current.periodicIntervalMinutes + 5,
                                serverUrl = if (index == 2) "https://cloud.example.com/dav" else current.serverUrl,
                            )
                        }
                    }
                }

                startGate.complete(Unit)
                appWriterJobs.awaitAll()
                syncWriterJobs.awaitAll()
                stopReaders.set(true)
                readerJobs.forEach { it.join() }
            }

            val finalAppSettings = concurrentRepo.getAppSettings()
            assertThat(finalAppSettings.defaultReminderMinutes).isEqualTo(15 + 20)
            assertThat(finalAppSettings.compactWatchCards).isTrue()
            assertThat(finalAppSettings.hapticsEnabled).isFalse()
            assertThat(finalAppSettings.showCompletedTasks).isFalse()

            val finalSyncConfig = concurrentRepo.getSyncConfig()
            assertThat(finalSyncConfig.periodicIntervalMinutes).isEqualTo(30 + 30)
            assertThat(finalSyncConfig.serverUrl).isEqualTo("https://cloud.example.com/dav")
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun updateAppSettings_retriesTransientAccessDeniedException_andFailsFastOnOtherErrors() = runTest(testDispatcher) {
        val backingDataStore = PreferenceDataStoreFactory.create(
            scope = TestScope(testDispatcher),
            produceFile = { File(tempFolder.newFolder(), "retry_settings.preferences_pb") },
        )

        val remainingAccessDeniedFailures = AtomicInteger(3)
        val totalWriteAttempts = AtomicInteger(0)
        var nonRetryableFailure: IOException? = null

        val flakyDataStore = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = backingDataStore.data

            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                totalWriteAttempts.incrementAndGet()
                nonRetryableFailure?.let { throw it }
                if (remainingAccessDeniedFailures.getAndDecrement() > 0) {
                    throw IOException(
                        "Unable to rename settings.preferences_pb.tmp to settings.preferences_pb",
                        AccessDeniedException("settings.preferences_pb"),
                    )
                }
                return backingDataStore.updateData(transform)
            }
        }

        val flakyRepo = DataStoreSettingsRepository(
            preferencesDataStore = flakyDataStore,
            credentialStore = InMemoryCredentialStore(),
            directoryDao = database.directoryDao(),
            ioDispatcher = testDispatcher,
        )

        // 3 transient AccessDeniedException failures succeed on attempt 4
        flakyRepo.updateAppSettings { it.copy(compactWatchCards = true) }
        assertThat(totalWriteAttempts.get()).isEqualTo(4)
        assertThat(flakyRepo.getAppSettings().compactWatchCards).isTrue()

        // Exhausting all 8 attempts rethrows the AccessDeniedException-wrapped IOException
        totalWriteAttempts.set(0)
        remainingAccessDeniedFailures.set(20)
        val exhausted = runCatching {
            flakyRepo.updateAppSettings { it.copy(hapticsEnabled = false) }
        }.exceptionOrNull()
        assertThat(exhausted).isInstanceOf(IOException::class.java)
        assertThat(generateSequence(exhausted) { it.cause }.any { it is AccessDeniedException }).isTrue()
        assertThat(totalWriteAttempts.get()).isEqualTo(8)

        // Non-AccessDeniedException IOException fails immediately on attempt 1
        totalWriteAttempts.set(0)
        remainingAccessDeniedFailures.set(0)
        nonRetryableFailure = IOException("Simulated disk full")
        val fastFail = runCatching {
            flakyRepo.updateAppSettings { it.copy(hapticsEnabled = false) }
        }.exceptionOrNull()
        assertThat(fastFail).isInstanceOf(IOException::class.java)
        assertThat(fastFail?.message).isEqualTo("Simulated disk full")
        assertThat(totalWriteAttempts.get()).isEqualTo(1)
    }

    @Test
    fun updateSyncConfig_rollsBackAndLeavesOldStateIntact_whenCredentialStoreOrDataStoreFails() = runBlocking {
        val backingDataStore = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            produceFile = { File(tempFolder.newFolder(), "atomic_sync.preferences_pb") },
        )
        var failNextPrefWrite = false
        val controllableDataStore = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = backingDataStore.data

            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                if (failNextPrefWrite) {
                    failNextPrefWrite = false
                    throw IOException("Simulated DataStore write failure")
                }
                return backingDataStore.updateData(transform)
            }
        }

        val credState = MutableStateFlow<CalDavCredentials?>(null)
        var failNextSaveCreds = false
        var failNextClearCreds = false
        val controllableCredStore = object : CredentialStore {
            override suspend fun getCredentials(): CalDavCredentials? = credState.value
            override suspend fun saveCredentials(credentials: CalDavCredentials) {
                if (failNextSaveCreds) {
                    failNextSaveCreds = false
                    throw IOException("Keystore save failed")
                }
                credState.value = credentials
            }

            override suspend fun clearCredentials() {
                if (failNextClearCreds) {
                    failNextClearCreds = false
                    throw IOException("Keystore clear failed")
                }
                credState.value = null
            }

            override fun observeCredentials(): Flow<CalDavCredentials?> = credState.asStateFlow()
        }

        val atomicRepo = DataStoreSettingsRepository(
            preferencesDataStore = controllableDataStore,
            credentialStore = controllableCredStore,
            directoryDao = database.directoryDao(),
            ioDispatcher = Dispatchers.IO,
        )

        val initialConfig = SyncConfig(
            mode = SyncMode.DIRECT_CALDAV,
            serverUrl = "https://old.example/dav",
            username = "alice",
            password = "old-password",
            selectedCollectionUrls = listOf("https://old.example/dav/tasks/"),
            periodicIntervalMinutes = 30,
            relayFallbackEnabled = true,
        )
        atomicRepo.updateSyncConfig { initialConfig }
        assertThat(atomicRepo.getSyncConfig()).isEqualTo(initialConfig)

        // 1) saveCredentials fails -> preferencesDataStore stays unchanged
        failNextSaveCreds = true
        val saveErr = runCatching {
            atomicRepo.updateSyncConfig {
                it.copy(
                    serverUrl = "https://new.example/dav",
                    username = "bob",
                    password = "new-password",
                )
            }
        }.exceptionOrNull()
        assertThat(saveErr).isInstanceOf(IOException::class.java)
        assertThat(atomicRepo.getSyncConfig()).isEqualTo(initialConfig)

        // 2) clearCredentials fails -> preferencesDataStore stays unchanged
        failNextClearCreds = true
        val clearErr = runCatching {
            atomicRepo.updateSyncConfig {
                SyncConfig(mode = SyncMode.LOCAL_ONLY)
            }
        }.exceptionOrNull()
        assertThat(clearErr).isInstanceOf(IOException::class.java)
        assertThat(atomicRepo.getSyncConfig()).isEqualTo(initialConfig)

        // 3) preferencesDataStore fails after saveCredentials succeeded -> credentialStore rolled back
        failNextPrefWrite = true
        val prefErr = runCatching {
            atomicRepo.updateSyncConfig {
                it.copy(
                    serverUrl = "https://rollback.example/dav",
                    username = "charlie",
                    password = "rollback-password",
                )
            }
        }.exceptionOrNull()
        assertThat(prefErr).isInstanceOf(IOException::class.java)
        assertThat(controllableCredStore.getCredentials()).isEqualTo(
            CalDavCredentials("alice", "old-password", serverUrl = "https://old.example/dav"),
        )
        assertThat(atomicRepo.getSyncConfig()).isEqualTo(initialConfig)
    }

    @Test
    fun taskWriteQueuedDuringAccountSwitchCannotMoveToReplacementAccount() = runTest {
        val saving = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val store = InMemoryCredentialStore()
        val slowStore = object : CredentialStore by store {
            override suspend fun saveCredentials(credentials: CalDavCredentials) {
                if (credentials.username == "bob") {
                    saving.complete(Unit)
                    resume.await()
                }
                store.saveCredentials(credentials)
            }
        }
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val prefs = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            File(tempFolder.newFolder(), "race.preferences_pb")
        }
        val repo = DataStoreSettingsRepository(prefs, slowStore, database.directoryDao(), dispatcher)
        val tasks = org.aralozkaya.weardo.shared.data.repository.RoomTaskRepository(database, dispatcher)
        repo.updateSyncConfig { it.copy(mode = SyncMode.DIRECT_CALDAV, serverUrl = "https://dav.example", username = "alice") }
        val switch = async(dispatcher) { repo.updateSyncConfig { it.copy(username = "bob") } }
        saving.await()
        val write = async(dispatcher) {
            runCatching {
                tasks.upsertLocalTask(org.aralozkaya.weardo.shared.model.TodoTask(
                    id = "race", uid = "race", collectionId = "local", summary = "Alice",
                ))
            }
        }
        assertThat(write.isCompleted).isFalse()
        resume.complete(Unit)
        switch.await()
        assertThat(write.await().exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
        assertThat(tasks.getPendingOperations()).isEmpty()
    }

    @Test
    fun observeSyncConfig_doesNotEmitSplitIntermediateState_duringUpdateSyncConfig() = runBlocking {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = PreferenceDataStoreFactory.create(
                scope = dsScope,
                produceFile = { File(tempFolder.newFolder(), "no_split_sync.preferences_pb") },
            )
            val credState = MutableStateFlow<CalDavCredentials?>(null)
            val slowCredStore = object : CredentialStore {
                override suspend fun getCredentials(): CalDavCredentials? = credState.value
                override suspend fun saveCredentials(credentials: CalDavCredentials) {
                    delay(30)
                    credState.value = credentials
                }

                override suspend fun clearCredentials() {
                    delay(30)
                    credState.value = null
                }

                override fun observeCredentials(): Flow<CalDavCredentials?> = credState.asStateFlow()
            }

            val repo = DataStoreSettingsRepository(
                preferencesDataStore = dataStore,
                credentialStore = slowCredStore,
                directoryDao = database.directoryDao(),
                ioDispatcher = Dispatchers.IO,
            )

            repo.updateSyncConfig {
                SyncConfig(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = "https://old.example/dav",
                    username = "alice",
                    password = "old-password",
                )
            }

            val observed = mutableListOf<SyncConfig>()
            val collector = launch(Dispatchers.IO) {
                repo.observeSyncConfig().collect { config ->
                    synchronized(observed) { observed += config }
                }
            }
            try {
                withTimeout(5_000) {
                    while (synchronized(observed) { observed.isEmpty() }) {
                        delay(10)
                    }
                }
                repo.updateSyncConfig {
                    it.copy(
                        serverUrl = "https://mid.example/dav",
                        username = "charlie",
                        password = "mid-password",
                    )
                }
                withTimeout(5_000) {
                    while (synchronized(observed) { observed.lastOrNull()?.serverUrl != "https://mid.example/dav" }) {
                        delay(10)
                    }
                }
            } finally {
                collector.cancel()
            }

            val snapshot = synchronized(observed) { observed.toList() }
            assertThat(snapshot).isNotEmpty()
            snapshot.forEach { emitted ->
                val isOld = emitted.serverUrl == "https://old.example/dav" &&
                    emitted.username == "alice" &&
                    emitted.password == "old-password"
                val isMid = emitted.serverUrl == "https://mid.example/dav" &&
                    emitted.username == "charlie" &&
                    emitted.password == "mid-password"
                assertThat(isOld || isMid).isTrue()
            }
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun observeAppSettingsAndDirectories_distinctUntilChanged_suppressesUnrelatedOrDuplicateEmissions() =
        runBlocking {
            val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val dataStore = PreferenceDataStoreFactory.create(
                    scope = dsScope,
                    produceFile = { File(tempFolder.newFolder(), "distinct_settings.preferences_pb") },
                )
                val repo = DataStoreSettingsRepository(
                    preferencesDataStore = dataStore,
                    credentialStore = InMemoryCredentialStore(),
                    directoryDao = database.directoryDao(),
                    ioDispatcher = Dispatchers.IO,
                )

                val appEmissions = mutableListOf<AppSettings>()
                val dirEmissions = mutableListOf<List<CalDavDirectory>>()
                val appJob = launch(Dispatchers.IO) {
                    repo.observeAppSettings().collect { synchronized(appEmissions) { appEmissions += it } }
                }
                val dirJob = launch(Dispatchers.IO) {
                    repo.observeDirectories().collect { synchronized(dirEmissions) { dirEmissions += it } }
                }
                try {
                    withTimeout(5_000) {
                        while (synchronized(appEmissions) { appEmissions.size } < 1 ||
                            synchronized(dirEmissions) { dirEmissions.size } < 1
                        ) {
                            delay(10)
                        }
                    }

                    // Write unrelated preference key + no-op updateAppSettings -> must not re-emit
                    dataStore.edit { it[stringPreferencesKey("unrelated_key")] = "v1" }
                    repo.updateAppSettings { it }
                    delay(80)
                    assertThat(synchronized(appEmissions) { appEmissions.size }).isEqualTo(1)

                    // Real AppSettings change -> emits once
                    repo.updateAppSettings { it.copy(compactWatchCards = true) }
                    withTimeout(5_000) {
                        while (synchronized(appEmissions) { appEmissions.size } < 2) {
                            delay(10)
                        }
                    }
                    assertThat(synchronized(appEmissions) { appEmissions.last().compactWatchCards }).isTrue()

                    // Save identical directories twice -> emits only once for the change
                    val dirs = listOf(
                        CalDavDirectory(
                            url = "https://cal.example.com/tasks/",
                            displayName = "Tasks",
                            supportedComponents = setOf("VTODO"),
                            supportsVTodo = true,
                        ),
                    )
                    repo.saveDirectories(dirs)
                    withTimeout(5_000) {
                        while (synchronized(dirEmissions) { dirEmissions.size } < 2) {
                            delay(10)
                        }
                    }
                    repo.saveDirectories(dirs)
                    delay(80)
                    assertThat(synchronized(dirEmissions) { dirEmissions.size }).isEqualTo(2)
                } finally {
                    appJob.cancel()
                    dirJob.cancel()
                }
            } finally {
                dsScope.cancel()
            }
        }

    @Test
    fun tinkCredentialStore_recoversFromCorruptedCipherFileWithoutThrowing() = runBlocking {
        AeadConfig.register()
        val aead = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
            .getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        val storeFile = File(tempFolder.newFolder(), "weardo_credentials.pb")

        val job1 = SupervisorJob()
        val scope1 = CoroutineScope(job1 + Dispatchers.IO)
        val initialStore = TinkCredentialStore.createWithAead(
            aead = aead,
            storeFile = storeFile,
            ioDispatcher = Dispatchers.IO,
            scope = scope1,
        )
        initialStore.saveCredentials(CalDavCredentials("alice", "s3cr3t"))
        assertThat(initialStore.getCredentials()).isEqualTo(CalDavCredentials("alice", "s3cr3t"))
        job1.cancelAndJoin()

        // Corrupt the encrypted file on disk
        storeFile.writeBytes("not-valid-aead-ciphertext".toByteArray())

        val job2 = SupervisorJob()
        val scope2 = CoroutineScope(job2 + Dispatchers.IO)
        try {
            val recoveredStore = TinkCredentialStore.createWithAead(
                aead = aead,
                storeFile = storeFile,
                ioDispatcher = Dispatchers.IO,
                scope = scope2,
            )
            assertThat(recoveredStore.getCredentials()).isNull()

            recoveredStore.saveCredentials(CalDavCredentials("alice", "new-s3cr3t"))
            assertThat(recoveredStore.getCredentials()).isEqualTo(CalDavCredentials("alice", "new-s3cr3t"))
        } finally {
            job2.cancelAndJoin()
        }
    }

    @Test
    fun syncConfig_rejectsMismatchedBoundCredentials_andClearsDirectoriesOnAccountSwitch() =
        runTest(testDispatcher) {
            repository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = "https://server-a.example.com/dav",
                    username = "alice",
                    password = "pw-a",
                )
            }
            repository.saveDirectories(
                listOf(
                    CalDavDirectory(
                        url = "https://server-a.example.com/dav/tasks/",
                        displayName = "Server A Tasks",
                        supportedComponents = setOf("VTODO"),
                        supportsVTodo = true,
                    ),
                ),
            )
            assertThat(repository.observeDirectories().first()).hasSize(1)

            val original = repository.getSyncConfig()
            credentialStore.saveCredentials(CalDavCredentials("alice", "replacement"))
            assertThat(repository.getSyncConfig().password).isEmpty()
            credentialStore.saveCredentials(
                CalDavCredentials("alice", "replacement", serverUrl = "https://server-a.example.com/DAV"),
            )
            assertThat(repository.getSyncConfig().password).isEmpty()

            // Simulate a crash mid-switch where credentials belong to server-b while prefs still say server-a
            credentialStore.saveCredentials(
                CalDavCredentials(
                    username = "alice",
                    password = "pw-b",
                    serverUrl = "https://server-b.example.com/dav",
                ),
            )
            assertThat(repository.getSyncConfig().password).isEmpty()

            // Switching accounts via updateSyncConfig clears cached directories
            repository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = "https://server-b.example.com/dav",
                    username = "bob",
                    password = "pw-bob",
                )
            }
            assertThat(repository.observeDirectories().first()).isEmpty()
            assertThat(repository.getSyncConfig().password).isEqualTo("pw-bob")
            repository.saveDirectoriesFor(
                original, listOf(CalDavDirectory("https://server-a.example.com/dav/", "Old", setOf("VTODO"), supportsVTodo = true)),
            )
            assertThat(repository.observeDirectories().first()).isEmpty()
        }

    @Test
    fun updateSyncConfig_directoryDeleteFailure_doesNotRollbackCredentialsAndRetriesInvalidation() =
        runTest(testDispatcher) {
            val prefsStore = PreferenceDataStoreFactory.create(
                scope = TestScope(testDispatcher),
                produceFile = { File(tempFolder.newFolder(), "post_commit_invalidation.preferences_pb") },
            )
            val realDao = database.directoryDao()
            var failDeleteAll = false
            val flakyDao = object : org.aralozkaya.weardo.shared.data.db.DirectoryDao by realDao {
                override suspend fun deleteAll() {
                    if (failDeleteAll) {
                        failDeleteAll = false
                        throw IOException("Simulated directory cache delete failure")
                    }
                    realDao.deleteAll()
                }
            }
            val repo = DataStoreSettingsRepository(
                preferencesDataStore = prefsStore,
                credentialStore = InMemoryCredentialStore(),
                directoryDao = flakyDao,
                ioDispatcher = testDispatcher,
            )
            repo.updateSyncConfig {
                it.copy(
                    mode = SyncMode.DIRECT_CALDAV,
                    serverUrl = "https://server-a.example/dav",
                    username = "alice",
                    password = "pw-a",
                )
            }
            repo.saveDirectories(
                listOf(
                    CalDavDirectory(
                        url = "https://server-a.example/dav/tasks/",
                        displayName = "A",
                        supportedComponents = setOf("VTODO"),
                        supportsVTodo = true,
                    ),
                ),
            )
            assertThat(repo.observeDirectories().first()).hasSize(1)

            // Switching accounts fails post-commit directoryDao.deleteAll()
            failDeleteAll = true
            val err = runCatching {
                repo.updateSyncConfig {
                    it.copy(
                        mode = SyncMode.DIRECT_CALDAV,
                        serverUrl = "https://server-b.example/dav",
                        username = "bob",
                        password = "pw-b",
                    )
                }
            }.exceptionOrNull()
            assertThat(err).isInstanceOf(IOException::class.java)

            // Credentials and prefs MUST stay consistent (new account intact, NOT rolled back to pw-a!)
            val afterFailure = repo.getSyncConfig()
            assertThat(afterFailure.serverUrl).isEqualTo("https://server-b.example/dav")
            assertThat(afterFailure.username).isEqualTo("bob")
            assertThat(afterFailure.password).isEqualTo("pw-b")
            // Stale Account A directories MUST be hidden while invalidation is pending
            assertThat(repo.observeDirectories().first()).isEmpty()

            // Retrying updateSyncConfig completes directory invalidation cleanly
            repo.updateSyncConfig { it.copy(periodicIntervalMinutes = 45) }
            assertThat(realDao.getDirectories()).isEmpty()
            assertThat(repo.observeDirectories().first()).isEmpty()
        }

    @Test
    fun commitCollectionMove_preservesUniqueOldUrlInvariantAcrossCycleAndSubsequentMove() = runTest(testDispatcher) {
        val prefs = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            File(tempFolder.newFolder(), "cycle_moves.preferences_pb")
        }
        val repo = DataStoreSettingsRepository(prefs, InMemoryCredentialStore(), database.directoryDao(), testDispatcher)
        val p = "https://cal.example/p/"
        val q = "https://cal.example/q/"
        val r = "https://cal.example/r/"
        val s = "https://cal.example/s/"
        val t = "https://cal.example/t/"

        repo.commitCollectionMove(p, q, canApply = { true }, transform = { it })
        repo.commitCollectionMove(r, s, canApply = { true }, transform = { it })
        repo.commitCollectionMove(q, r, canApply = { true }, transform = { it })
        repo.commitCollectionMove(s, p, canApply = { true }, transform = { it })

        val initialMoves = repo.getPendingCollectionMoves()
        assertThat(initialMoves.all { it.moveId.isNotBlank() }).isTrue()
        assertThat(initialMoves.map { it.oldUrl to it.newUrl }).containsExactly(
            p to r,
            r to p,
            q to r,
            s to p,
        )

        // Subsequent P -> T keeps P -> R without duplicating oldUrl = P while updating incoming R -> T and S -> T.
        repo.commitCollectionMove(p, t, canApply = { true }, transform = { it })
        val afterMove = repo.getPendingCollectionMoves()
        assertThat(afterMove.all { it.moveId.isNotBlank() }).isTrue()
        assertThat(afterMove.map { it.oldUrl }).containsNoDuplicates()
        assertThat(afterMove.map { it.oldUrl to it.newUrl }).containsExactly(
            p to r,
            q to r,
            r to t,
            s to t,
        )
    }

    @Test
    fun commitCollectionMove_canonicalizesUnicodeAndIpv6OriginsAndExcludesDifferingPorts() = runTest(testDispatcher) {
        val unicodePrefs = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            File(tempFolder.newFolder(), "unicode_origin.preferences_pb")
        }
        val unicodeRepo = DataStoreSettingsRepository(
            unicodePrefs, InMemoryCredentialStore(), database.directoryDao(), testDispatcher,
        )
        val foreignPort = "https://bücher.example:8443/foreign/"
        val punycodeB = "https://xn--bcher-kva.example/b/"
        val punycodeC = "https://xn--bcher-kva.example/c/"
        val punycodeZ = "https://xn--bcher-kva.example/z/"
        unicodeRepo.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = "https://bücher.example/",
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(foreignPort, punycodeB, punycodeC),
            )
        }
        unicodeRepo.commitCollectionMove(
            oldUrl = punycodeB,
            newUrl = punycodeZ,
            canApply = { true },
            transform = { current ->
                current.copy(
                    selectedCollectionUrls = current.selectedCollectionUrls
                        .map { if (it == punycodeB) punycodeZ else it }
                        .sorted(),
                )
            },
        )
        assertThat(unicodeRepo.getDefaultCollectionUrl()).isEqualTo(punycodeZ)
        assertThat(unicodeRepo.getRedirectedCollectionUrls()).containsExactly(punycodeZ)

        val ipv6Prefs = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            File(tempFolder.newFolder(), "ipv6_origin.preferences_pb")
        }
        val ipv6Repo = DataStoreSettingsRepository(
            ipv6Prefs, InMemoryCredentialStore(), database.directoryDao(), testDispatcher,
        )
        val ipv6ForeignPort = "https://[2001:db8::1]:8443/foreign/"
        val ipv6B = "https://[2001:db8::1]/b/"
        val ipv6C = "https://[2001:db8::1]/c/"
        val ipv6Z = "https://[2001:db8::1]/z/"
        ipv6Repo.updateSyncConfig {
            it.copy(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = "https://[2001:db8:0::1]/",
                username = "alice",
                password = "secret",
                selectedCollectionUrls = listOf(ipv6ForeignPort, ipv6B, ipv6C),
            )
        }
        ipv6Repo.commitCollectionMove(
            oldUrl = ipv6B,
            newUrl = ipv6Z,
            canApply = { true },
            transform = { current ->
                current.copy(
                    selectedCollectionUrls = current.selectedCollectionUrls
                        .map { if (it == ipv6B) ipv6Z else it }
                        .sorted(),
                )
            },
        )
        assertThat(ipv6Repo.getDefaultCollectionUrl()).isEqualTo(ipv6Z)
        assertThat(ipv6Repo.getRedirectedCollectionUrls()).containsExactly(ipv6Z)
    }
}
