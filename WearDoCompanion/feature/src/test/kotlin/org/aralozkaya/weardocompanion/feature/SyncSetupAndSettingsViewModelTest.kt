package org.aralozkaya.weardocompanion.feature

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardo.shared.model.CalDavDirectory
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskSortOrder
import org.aralozkaya.weardo.shared.model.ThemeMode
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.DmfsAvailability
import org.aralozkaya.weardo.shared.sync.DmfsFetchResult
import org.aralozkaya.weardo.shared.sync.DmfsTasksBridge
import org.aralozkaya.weardo.shared.sync.SyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardocompanion.feature.ui.onboarding.OnboardingStep
import org.aralozkaya.weardocompanion.feature.ui.onboarding.OnboardingViewModel
import org.aralozkaya.weardocompanion.feature.ui.settings.SettingsViewModel
import org.aralozkaya.weardocompanion.feature.ui.setup.SyncSetupViewModel
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallClient
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallCoordinator
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallState
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchNode
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class SyncSetupAndSettingsViewModelTest {

    @get:Rule
    val serverRule = MockWebServerRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var container: TestWearDoAppContainer
    private lateinit var recordingCoordinator: RecordingSyncCoordinator
    private val trackedViewModelStores = mutableListOf<ViewModelStore>()
    private val trackedViewModelJobs = mutableListOf<Job>()

    private inline fun <reified T : ViewModel> createTrackedViewModel(
        crossinline create: () -> T,
    ): T {
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <VM : ViewModel> create(modelClass: Class<VM>): VM = create() as VM
        }
        val vm = ViewModelProvider(store, factory)[T::class.java]
        trackedViewModelStores += store
        trackedViewModelJobs += vm.viewModelScope.coroutineContext.job
        return vm
    }

    private fun clearAndJoinTrackedViewModels(onAfterClearBeforeJoin: () -> Unit = {}) {
        val stores = trackedViewModelStores.toList()
        val jobs = trackedViewModelJobs.toList()
        trackedViewModelStores.clear()
        trackedViewModelJobs.clear()
        stores.forEach { it.clear() }
        onAfterClearBeforeJoin()
        runBlocking {
            withTimeout(5_000) {
                jobs.forEach { it.join() }
            }
        }
    }

    @Before
    fun setUp() {
        trackedViewModelStores.clear()
        trackedViewModelJobs.clear()
        Dispatchers.setMain(Dispatchers.Unconfined)
        val context = ApplicationProvider.getApplicationContext<Context>()
        recordingCoordinator = RecordingSyncCoordinator()
        container = TestWearDoAppContainer(
            context = context,
            tempDir = tempFolder.newFolder(),
            ioDispatcher = Dispatchers.IO,
            customSyncCoordinator = recordingCoordinator,
        )
    }

    @After
    fun tearDown() {
        try {
            clearAndJoinTrackedViewModels()
            if (::container.isInitialized) {
                container.close()
            }
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            Dispatchers.resetMain()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun setup_discoversOnlyVTodoDirectories_clampsIntervalTo15_withoutPublishingDirectCredentials() = runBlocking {
        val server = serverRule.server
        val baseUrl = server.url("/dav/").toString()

        server.enqueue(
            MockResponse.Builder().code(207).body(
                """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>/dav/</D:href>
                    <D:propstat>
                      <D:prop><C:calendar-home-set><D:href>/dav/calendars/alice/</D:href></C:calendar-home-set></D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
                """.trimIndent(),
            ).build(),
        )
        server.enqueue(
            MockResponse.Builder().code(207).body(
                """
                <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:response>
                    <D:href>/dav/calendars/alice/events/</D:href>
                    <D:propstat>
                      <D:prop>
                        <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
                        <D:displayname>Events</D:displayname>
                        <C:supported-calendar-component-set><C:comp name="VEVENT"/></C:supported-calendar-component-set>
                      </D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                  <D:response>
                    <D:href>/dav/calendars/alice/tasks/</D:href>
                    <D:propstat>
                      <D:prop>
                        <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
                        <D:displayname>Tasks</D:displayname>
                        <C:supported-calendar-component-set><C:comp name="VTODO"/></C:supported-calendar-component-set>
                      </D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
                """.trimIndent(),
            ).build(),
        )

        val vm = createTrackedViewModel {
            SyncSetupViewModel(
                settingsRepository = container.settingsRepository,
                taskRepository = container.taskRepository,
                calDavClient = container.calDavClient,
                dmfsTasksBridge = container.dmfsTasksBridge,
                wearDataLayerClient = container.wearDataLayerClient,
                syncCoordinator = container.syncCoordinator,
                ioDispatcher = Dispatchers.IO,
            )
        }
        withTimeout(5_000) { vm.uiState.first { it.isLoaded } }

        vm.selectMode(SyncMode.DIRECT_CALDAV)
        vm.updateServerUrl(baseUrl)
        vm.updateUsername("alice")
        vm.updatePassword("secret")
        vm.discoverDirectories()

        val afterDiscover = withTimeout(5_000) {
            vm.uiState.first { !it.isDiscovering && it.discoveredDirectories.isNotEmpty() }
        }
        assertThat(afterDiscover.discoveredDirectories).hasSize(1)
        assertThat(afterDiscover.discoveredDirectories.single().displayName).isEqualTo("Tasks")

        vm.updateIntervalMinutes(5)
        assertThat(vm.uiState.value.periodicIntervalMinutes).isEqualTo(15)

        vm.saveAndSync()
        withTimeout(5_000) {
            vm.uiState.first { !it.isSavingAndSyncing && it.statusMessage != null }
        }
        assertThat(recordingCoordinator.scheduledIntervals).containsExactly(15)
        assertThat(recordingCoordinator.syncTriggers).isNotEmpty()
        assertThat(container.fakeWearDataLayerClient.pushedConfigs).isEmpty()
        assertThat(container.settingsRepository.getSyncConfig().periodicIntervalMinutes).isEqualTo(15)
    }

    @Test
    fun settings_nonSyncPreferencesPersistIndependentlyOfLocalOnlySyncMode() = runBlocking {
        val settingsVm = createTrackedViewModel {
            SettingsViewModel(
                settingsRepository = container.settingsRepository,
                taskRepository = container.taskRepository,
                icsFileService = container.icsFileService,
                reminderScheduler = container.reminderScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
            )
        }

        settingsVm.setThemeMode(ThemeMode.DARK)
        settingsVm.setUseDynamicColor(false)
        settingsVm.setShowCompletedTasks(false)
        settingsVm.setSortOrder(TaskSortOrder.PRIORITY)
        settingsVm.setDefaultPriority(1)
        settingsVm.setDefaultReminderMinutes(30)
        settingsVm.setHapticsEnabled(false)

        val persisted = withTimeout(5_000) {
            container.settingsRepository.observeAppSettings().first {
                it.themeMode == ThemeMode.DARK &&
                    !it.useDynamicColor &&
                    !it.showCompletedTasks &&
                    it.sortOrder == TaskSortOrder.PRIORITY &&
                    it.defaultPriority == 1 &&
                    it.defaultReminderMinutes == 30 &&
                    !it.hapticsEnabled
            }
        }
        assertThat(persisted.themeMode).isEqualTo(ThemeMode.DARK)
        assertThat(container.settingsRepository.getSyncConfig().mode).isEqualTo(SyncMode.LOCAL_ONLY)
    }

    @Test
    fun setup_userEditsMadeBeforeAsyncLoadCompletes_areNotOverwritten() {
        runBlocking {
            container.settingsRepository.updateSyncConfig {
                it.copy(
                    mode = SyncMode.LOCAL_ONLY,
                    periodicIntervalMinutes = 30,
                    relayFallbackEnabled = true,
                    selectedCollectionUrls = listOf("https://cal.example.com/old/"),
                )
            }

            val loadGate = CompletableDeferred<Unit>()
            val gatedSettingsRepository = object : SettingsRepository by container.settingsRepository {
                override suspend fun getSyncConfig(): SyncConfig {
                    loadGate.await()
                    return container.settingsRepository.getSyncConfig()
                }
            }

            val vm = createTrackedViewModel {
                SyncSetupViewModel(
                    settingsRepository = gatedSettingsRepository,
                    taskRepository = container.taskRepository,
                    calDavClient = container.calDavClient,
                    dmfsTasksBridge = container.dmfsTasksBridge,
                    wearDataLayerClient = container.wearDataLayerClient,
                    syncCoordinator = container.syncCoordinator,
                    ioDispatcher = Dispatchers.IO,
                )
            }

            // User edits fields BEFORE init's loadCurrentConfig() finishes awaiting loadGate
            vm.selectMode(SyncMode.DIRECT_CALDAV)
            vm.updateIntervalMinutes(90)
            vm.updateRelayFallbackEnabled(false)
            vm.toggleDirectorySelection("https://cal.example.com/new/")

            loadGate.complete(Unit)
            withTimeout(5_000) { vm.uiState.first { it.isLoaded } }

            val state = vm.uiState.value
            assertThat(state.mode).isEqualTo(SyncMode.DIRECT_CALDAV)
            assertThat(state.periodicIntervalMinutes).isEqualTo(90)
            assertThat(state.relayFallbackEnabled).isFalse()
            assertThat(state.selectedCollectionUrls).containsExactly("https://cal.example.com/new/")
        }
    }

    @Test
    fun settingsViewModel_andSyncSetupViewModel_surfaceStorageFailureWithoutCrashingScope(): Unit = runBlocking {
        var failNextAppWrite = true
        var failNextSyncWrite = true
        val failingRepo = object : SettingsRepository by container.settingsRepository {
            override suspend fun updateAppSettings(transform: (AppSettings) -> AppSettings) {
                if (failNextAppWrite) {
                    failNextAppWrite = false
                    throw java.io.IOException("Simulated companion settings failure")
                }
                container.settingsRepository.updateAppSettings(transform)
            }

            override suspend fun updateSyncConfig(transform: (SyncConfig) -> SyncConfig) {
                if (failNextSyncWrite) {
                    failNextSyncWrite = false
                    throw java.io.IOException("Simulated companion sync config failure")
                }
                container.settingsRepository.updateSyncConfig(transform)
            }
        }

        val settingsVm = createTrackedViewModel {
            SettingsViewModel(
                settingsRepository = failingRepo,
                taskRepository = container.taskRepository,
                icsFileService = container.icsFileService,
                reminderScheduler = container.reminderScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
            )
        }
        val collector = launch { settingsVm.uiState.collect { } }
        try {
            settingsVm.setHapticsEnabled(false)
            withTimeout(5_000) {
                settingsVm.uiState.first { it.statusMessage == "Simulated companion settings failure" }
            }
            settingsVm.clearStatusMessage()
            settingsVm.setThemeMode(ThemeMode.DARK)
            withTimeout(5_000) {
                settingsVm.uiState.first { it.appSettings.themeMode == ThemeMode.DARK }
            }
        } finally {
            collector.cancel()
        }

        val setupVm = createTrackedViewModel {
            SyncSetupViewModel(
                settingsRepository = failingRepo,
                taskRepository = container.taskRepository,
                calDavClient = container.calDavClient,
                dmfsTasksBridge = container.dmfsTasksBridge,
                wearDataLayerClient = container.wearDataLayerClient,
                syncCoordinator = container.syncCoordinator,
                ioDispatcher = Dispatchers.IO,
            )
        }
        withTimeout(5_000) { setupVm.uiState.first { it.isLoaded } }
        setupVm.selectMode(SyncMode.LOCAL_ONLY)
        setupVm.saveAndSync()
        withTimeout(5_000) {
            setupVm.uiState.first { !it.isSavingAndSyncing && it.errorMessage == "Simulated companion sync config failure" }
        }
        setupVm.saveAndSync()
        withTimeout(5_000) {
            setupVm.uiState.first { !it.isSavingAndSyncing && it.statusMessage != null && it.errorMessage == null }
        }
    }

    @Test
    fun refreshDmfsStatus_catchesUnexpectedExceptionWithoutCrashingScope() = runBlocking {
        var shouldThrow = true
        val flakyBridge = object : DmfsTasksBridge {
            override suspend fun checkAvailability(): DmfsAvailability {
                if (shouldThrow) {
                    throw IllegalStateException("DMFS binder crashed")
                }
                return DmfsAvailability.Available
            }

            override suspend fun fetchAllTasks(): DmfsFetchResult = DmfsFetchResult(emptyList(), emptyMap())
            override suspend fun upsertTask(task: TodoTask): String? = task.uid
            override suspend fun deleteTask(taskUid: String, collectionId: String): Boolean = true
        }

        val vm = createTrackedViewModel {
            SyncSetupViewModel(
                settingsRepository = container.settingsRepository,
                taskRepository = container.taskRepository,
                calDavClient = container.calDavClient,
                dmfsTasksBridge = flakyBridge,
                wearDataLayerClient = container.wearDataLayerClient,
                syncCoordinator = container.syncCoordinator,
                ioDispatcher = Dispatchers.IO,
            )
        }
        withTimeout(5_000) { vm.uiState.first { it.isLoaded } }

        vm.selectMode(SyncMode.DAVX5_PROVIDER)
        val afterCrash = withTimeout(5_000) {
            vm.uiState.first { it.errorMessage == "DMFS binder crashed" }
        }
        assertThat(afterCrash.dmfsAvailability).isEqualTo(DmfsAvailability.ProviderMissing)

        // Scope remains alive and recovers on subsequent refresh
        shouldThrow = false
        vm.refreshDmfsStatus()
        val recovered = withTimeout(5_000) {
            vm.uiState.first { it.dmfsAvailability == DmfsAvailability.Available }
        }
        assertThat(recovered.dmfsAvailability).isEqualTo(DmfsAvailability.Available)
    }

    @Test
    fun concurrentSaveAndSync_andDiscoverDirectories_keepLoadingFlagsTrueUntilAllComplete_andResetOnCancellation() =
        runBlocking {
            val server = serverRule.server
            server.enqueue(
                MockResponse.Builder().code(207).body(
                    """
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>/dav/</D:href>
                        <D:propstat>
                          <D:prop><C:calendar-home-set><D:href>/dav/calendars/alice/</D:href></C:calendar-home-set></D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent(),
                ).build(),
            )
            server.enqueue(
                MockResponse.Builder().code(207).body("""<D:multistatus xmlns:D="DAV:"/>""").build(),
            )

            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val releaseSecond = CompletableDeferred<Unit>()
            val callIndex = AtomicInteger(0)

            val gatedCoordinator = object : SyncCoordinator {
                override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
                    val idx = callIndex.incrementAndGet()
                    if (idx == 1) {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    } else {
                        secondStarted.complete(Unit)
                        releaseSecond.await()
                    }
                    return SyncOutcome.Success(1, 0, 0)
                }

                override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
                override fun cancelPeriodicSync() = Unit
            }

            val vm = createTrackedViewModel {
                SyncSetupViewModel(
                    settingsRepository = container.settingsRepository,
                    taskRepository = container.taskRepository,
                    calDavClient = container.calDavClient,
                    dmfsTasksBridge = container.dmfsTasksBridge,
                    wearDataLayerClient = container.wearDataLayerClient,
                    syncCoordinator = gatedCoordinator,
                    ioDispatcher = Dispatchers.IO,
                )
            }
            withTimeout(5_000) { vm.uiState.first { it.isInitialized } }

            vm.selectMode(SyncMode.DIRECT_CALDAV)
            vm.updateServerUrl(server.url("/dav/").toString())

            // Concurrent saveAndSync: isSavingAndSyncing must stay true until BOTH complete
            vm.saveAndSync()
            withTimeout(5_000) { firstStarted.await() }
            vm.saveAndSync()
            assertThat(vm.uiState.value.isSavingAndSyncing).isTrue()

            releaseFirst.complete(Unit)
            withTimeout(5_000) { secondStarted.await() }
            assertThat(vm.uiState.value.isSavingAndSyncing).isTrue()

            releaseSecond.complete(Unit)
            withTimeout(5_000) { vm.uiState.first { !it.isSavingAndSyncing } }
            assertThat(callIndex.get()).isEqualTo(2)

            // discoverDirectories cancelled mid-flight via gated MockWebServer -> resets flag & next discovery succeeds
            val discoverStarted = CompletableDeferred<Unit>()
            val releaseDiscover = CompletableDeferred<Unit>()
            var shouldGateDiscover = true
            server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                    if (shouldGateDiscover) {
                        discoverStarted.complete(Unit)
                        runBlocking { releaseDiscover.await() }
                    }
                    return MockResponse.Builder()
                        .code(207)
                        .addHeader("Content-Type", "application/xml; charset=utf-8")
                        .body(
                            """<?xml version="1.0" encoding="utf-8"?>
<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
  <D:response>
    <D:href>/dav/tasks/</D:href>
    <D:propstat>
      <D:prop>
        <D:displayname>Recovered Tasks</D:displayname>
        <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
        <C:supported-calendar-component-set><C:comp name="VTODO"/></C:supported-calendar-component-set>
      </D:prop>
      <D:status>HTTP/1.1 200 OK</D:status>
    </D:propstat>
  </D:response>
</D:multistatus>""",
                        )
                        .build()
                }
            }
            val beforeChildren = vm.viewModelScope.coroutineContext.job.children.toSet()
            vm.discoverDirectories()
            withTimeout(5_000) { discoverStarted.await() }
            val activeDiscoverJob = vm.viewModelScope.coroutineContext.job.children.first { it !in beforeChildren }
            activeDiscoverJob.cancel(CancellationException("Cancel in-flight discovery"))
            releaseDiscover.complete(Unit)
            withTimeout(5_000) { activeDiscoverJob.join() }
            assertThat(activeDiscoverJob.isCancelled).isTrue()
            withTimeout(5_000) { vm.uiState.first { !it.isDiscovering } }
            assertThat(vm.uiState.value.isDiscovering).isFalse()
            assertThat(vm.uiState.value.errorMessage).isNull()

            shouldGateDiscover = false
            vm.discoverDirectories()
            val afterRetry = withTimeout(5_000) {
                vm.uiState.first { !it.isDiscovering && it.discoveredDirectories.isNotEmpty() }
            }
            assertThat(afterRetry.discoveredDirectories.single().displayName).isEqualTo("Recovered Tasks")
        }

    @Test
    fun settingsViewModel_clearsStaleError_onSubsequentSuccessfulUpdateSettings() = runBlocking {
        var failFirstWrite = true
        val flakyRepo = object : SettingsRepository by container.settingsRepository {
            override suspend fun updateAppSettings(transform: (AppSettings) -> AppSettings) {
                if (failFirstWrite) {
                    failFirstWrite = false
                    throw java.io.IOException("Transient settings write error")
                }
                container.settingsRepository.updateAppSettings(transform)
            }
        }

        val settingsVm = createTrackedViewModel {
            SettingsViewModel(
                settingsRepository = flakyRepo,
                taskRepository = container.taskRepository,
                icsFileService = container.icsFileService,
                reminderScheduler = container.reminderScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
            )
        }
        val collector = launch { settingsVm.uiState.collect { } }
        try {
            settingsVm.setHapticsEnabled(false)
            withTimeout(5_000) {
                settingsVm.uiState.first { it.statusMessage == "Transient settings write error" }
            }

            // Without calling clearStatusMessage(), a subsequent successful update clears the error
            settingsVm.setThemeMode(ThemeMode.DARK)
            withTimeout(5_000) {
                settingsVm.uiState.first { it.appSettings.themeMode == ThemeMode.DARK && it.statusMessage == null }
            }
            assertThat(settingsVm.uiState.value.statusMessage).isNull()
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun syncSetupViewModel_concurrentBurstsAndPreCancelledScope_neverWedgeFlags() = runBlocking {
        val fastClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val body = if (req.url.encodedPath.endsWith("/calendars/alice/")) {
                    """
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>/dav/calendars/alice/tasks/</D:href>
                        <D:propstat>
                          <D:prop>
                            <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
                            <D:displayname>Tasks</D:displayname>
                            <C:supported-calendar-component-set><C:comp name="VTODO"/></C:supported-calendar-component-set>
                          </D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent()
                } else {
                    """
                    <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                      <D:response>
                        <D:href>/dav/</D:href>
                        <D:propstat>
                          <D:prop><C:calendar-home-set><D:href>/dav/calendars/alice/</D:href></C:calendar-home-set></D:prop>
                          <D:status>HTTP/1.1 200 OK</D:status>
                        </D:propstat>
                      </D:response>
                    </D:multistatus>
                    """.trimIndent()
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(207)
                    .message("Multi-Status")
                    .body(body.toResponseBody("application/xml; charset=utf-8".toMediaType()))
                    .build()
            }
            .build()
        val fastCalDavClient = CalDavClient(
            baseClient = fastClient,
            ioDispatcher = Dispatchers.Default,
            allowInsecureHttp = true,
        )
        val fastSettingsRepo = object : SettingsRepository by container.settingsRepository {
            private var storedConfig = SyncConfig(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = "https://cal.example.com/dav/",
                username = "alice",
                password = "secret",
            )
            override suspend fun getSyncConfig(): SyncConfig = storedConfig
            override suspend fun updateSyncConfig(transform: (SyncConfig) -> SyncConfig) {
                storedConfig = transform(storedConfig)
            }
            override fun observeDirectories() = flowOf(emptyList<CalDavDirectory>())
            override suspend fun saveDirectoriesFor(
                config: SyncConfig,
                directories: List<CalDavDirectory>,
                appliedMoveIds: Collection<String>,
            ): Boolean = true
        }
        val fastTaskRepo = object : TaskRepository by container.taskRepository {
            override fun observeTasks(filter: org.aralozkaya.weardo.shared.model.TaskFilter) = flowOf(emptyList<TodoTask>())
        }
        val dmfsCalls = AtomicInteger(0)
        val fastBridge = object : DmfsTasksBridge {
            override suspend fun checkAvailability(): DmfsAvailability {
                val n = dmfsCalls.incrementAndGet()
                return if (n % 2 == 0) DmfsAvailability.Available else DmfsAvailability.ProviderMissing
            }
            override suspend fun fetchAllTasks(): DmfsFetchResult = DmfsFetchResult(emptyList(), emptyMap())
            override suspend fun upsertTask(task: TodoTask): String? = task.uid
            override suspend fun deleteTask(taskUid: String, collectionId: String): Boolean = true
        }

        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = SyncSetupViewModel(
                settingsRepository = fastSettingsRepo,
                taskRepository = fastTaskRepo,
                calDavClient = fastCalDavClient,
                dmfsTasksBridge = fastBridge,
                wearDataLayerClient = container.wearDataLayerClient,
                syncCoordinator = container.syncCoordinator,
                ioDispatcher = Dispatchers.Default,
            ) as T
        }
        val vm = ViewModelProvider(store, factory)[SyncSetupViewModel::class.java]
        trackedViewModelStores += store
        trackedViewModelJobs += vm.viewModelScope.coroutineContext.job
        withTimeout(5_000) { vm.uiState.first { it.isLoaded } }

        // 1. Concurrent off-Main bursts across discoverDirectories, saveAndSync, pushConfigToWatch, refreshDmfsStatus
        repeat(25) {
            val gate = CompletableDeferred<Unit>()
            val jobs = listOf(
                async(Dispatchers.Default) { gate.await(); vm.discoverDirectories() },
                async(Dispatchers.Default) { gate.await(); vm.discoverDirectories() },
                async(Dispatchers.Default) { gate.await(); vm.saveAndSync() },
                async(Dispatchers.Default) { gate.await(); vm.saveAndSync() },
                async(Dispatchers.Default) { gate.await(); vm.pushConfigToWatch() },
                async(Dispatchers.Default) { gate.await(); vm.pushConfigToWatch() },
                async(Dispatchers.Default) { gate.await(); vm.refreshDmfsStatus() },
                async(Dispatchers.Default) { gate.await(); vm.refreshDmfsStatus() },
            )
            gate.complete(Unit)
            jobs.awaitAll()
            while (true) {
                val children = vm.viewModelScope.coroutineContext.job.children.toList()
                if (children.isEmpty()) break
                children.forEach { it.join() }
            }
            val s = vm.uiState.value
            assertThat(s.isDiscovering).isFalse()
            assertThat(s.isSavingAndSyncing).isFalse()
            assertThat(s.isPushingToWatch).isFalse()
        }

        // 2. Pre-cancelled viewModelScope via ViewModelStore.clear() must NEVER strand active flags true
        store.clear()
        vm.discoverDirectories()
        vm.saveAndSync()
        vm.pushConfigToWatch()
        vm.refreshDmfsStatus()

        val afterClear = vm.uiState.value
        assertThat(afterClear.isDiscovering).isFalse()
        assertThat(afterClear.isSavingAndSyncing).isFalse()
        assertThat(afterClear.isPushingToWatch).isFalse()
    }

    @Test
    fun settingsViewModel_slowUpdateSettings_doesNotClobberNewerErrorOrImportStatus_andCheckWatchInstallIsolatesErrors(): Unit =
        runBlocking {
            val slowWriteStarted = CompletableDeferred<Unit>()
            val releaseSlowWrite = CompletableDeferred<Unit>()
            val writeCount = AtomicInteger(0)
            val racingRepo = object : SettingsRepository by container.settingsRepository {
                override suspend fun updateAppSettings(transform: (AppSettings) -> AppSettings) {
                    when (writeCount.incrementAndGet()) {
                        1 -> {
                            slowWriteStarted.complete(Unit)
                            releaseSlowWrite.await()
                            container.settingsRepository.updateAppSettings(transform)
                        }
                        2 -> throw java.io.IOException("Newer settings write failure")
                        else -> container.settingsRepository.updateAppSettings(transform)
                    }
                }
            }
            val throwingInstallClient = object : WatchInstallClient {
                override suspend fun getConnectedWatchNodes(): List<WatchNode> =
                    throw AssertionError("Simulated unrecoverable WatchInstallClient failure")
                override suspend fun getNodesWithCapability(capability: String): Set<String> = emptySet()
                override suspend fun launchWatchPlayStore(nodeId: String, packageName: String) = Unit
            }
            val throwingCoordinator = WatchInstallCoordinator(
                client = throwingInstallClient,
                ioDispatcher = Dispatchers.IO,
            )

            val vm = createTrackedViewModel {
                SettingsViewModel(
                    settingsRepository = racingRepo,
                    taskRepository = container.taskRepository,
                    icsFileService = container.icsFileService,
                    reminderScheduler = container.reminderScheduler,
                    watchInstallCoordinator = throwingCoordinator,
                    ioDispatcher = Dispatchers.IO,
                )
            }
            val vmBaseline = vm.viewModelScope.coroutineContext.job.children.toSet()
            val collector = launch { vm.uiState.collect { } }
            try {
                // 1. Slow updateSettings #1 starts; concurrent updateSettings #2 fails -> error must NOT be clobbered by #1
                vm.setThemeMode(ThemeMode.DARK)
                withTimeout(5_000) { slowWriteStarted.await() }
                vm.setHapticsEnabled(false)
                releaseSlowWrite.complete(Unit)

                withTimeout(5_000) {
                    vm.uiState.first { it.statusMessage == "Newer settings write failure" }
                }
                while (true) {
                    val children = vm.viewModelScope.coroutineContext.job.children
                        .filter { it !in vmBaseline }
                        .toList()
                    if (children.isEmpty()) break
                    children.forEach { it.join() }
                }
                assertThat(vm.uiState.value.statusMessage).isEqualTo("Newer settings write failure")

                // 2. Slow updateSettings #3 starts; concurrent importIcs finishes first -> import status must NOT be clobbered
                val slowWrite2Started = CompletableDeferred<Unit>()
                val releaseSlowWrite2 = CompletableDeferred<Unit>()
                val importFile = File(tempFolder.root, "concurrent_import.ics").apply {
                    writeText(
                        "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VTODO\r\nUID:imp-race-1\r\nSUMMARY:Imported\r\nEND:VTODO\r\nEND:VCALENDAR\r\n",
                    )
                }
                val racingRepo2 = object : SettingsRepository by container.settingsRepository {
                    override suspend fun updateAppSettings(transform: (AppSettings) -> AppSettings) {
                        slowWrite2Started.complete(Unit)
                        releaseSlowWrite2.await()
                        container.settingsRepository.updateAppSettings(transform)
                    }
                }
                val vm2 = createTrackedViewModel {
                    SettingsViewModel(
                        settingsRepository = racingRepo2,
                        taskRepository = container.taskRepository,
                        icsFileService = container.icsFileService,
                        reminderScheduler = container.reminderScheduler,
                        watchInstallCoordinator = throwingCoordinator,
                        ioDispatcher = Dispatchers.IO,
                    )
                }
                val vm2Baseline = vm2.viewModelScope.coroutineContext.job.children.toSet()
                val collector2 = launch { vm2.uiState.collect { } }
                try {
                    vm2.setThemeMode(ThemeMode.LIGHT)
                    withTimeout(5_000) { slowWrite2Started.await() }
                    vm2.importIcs(Uri.fromFile(importFile))
                    withTimeout(5_000) {
                        vm2.uiState.first { it.statusMessage?.contains("Imported 1 task") == true }
                    }
                    releaseSlowWrite2.complete(Unit)
                    while (true) {
                        val children = vm2.viewModelScope.coroutineContext.job.children
                            .filter { it !in vm2Baseline }
                            .toList()
                        if (children.isEmpty()) break
                        children.forEach { it.join() }
                    }
                    assertThat(vm2.uiState.value.statusMessage).contains("Imported 1 task")
                } finally {
                    collector2.cancel()
                }

                // 3. Throwing WatchInstallClient in checkWatchInstall does not crash viewModelScope
                vm.checkWatchInstall()
                while (true) {
                    val children = vm.viewModelScope.coroutineContext.job.children
                        .filter { it !in vmBaseline }
                        .toList()
                    if (children.isEmpty()) break
                    children.forEach { it.join() }
                }
                vm.setUseDynamicColor(false)
                withTimeout(5_000) {
                    vm.uiState.first { !it.appSettings.useDynamicColor }
                }
            } finally {
                collector.cancel()
            }
        }

    @Test
    fun syncSetupAndOnboarding_normalizeFragmentarySyncOutcomeFailure() = runBlocking {
        val failingCoordinator = object : SyncCoordinator {
            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome =
                SyncOutcome.Failure("ro", retryable = false)

            override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
            override fun cancelPeriodicSync() = Unit
        }

        val setupVm = createTrackedViewModel {
            SyncSetupViewModel(
                settingsRepository = container.settingsRepository,
                taskRepository = container.taskRepository,
                calDavClient = container.calDavClient,
                dmfsTasksBridge = container.dmfsTasksBridge,
                wearDataLayerClient = container.wearDataLayerClient,
                syncCoordinator = failingCoordinator,
                ioDispatcher = Dispatchers.IO,
            )
        }
        withTimeout(5_000) { setupVm.uiState.first { it.isLoaded } }

        setupVm.selectMode(SyncMode.DIRECT_CALDAV)
        setupVm.updateServerUrl("https://cal.example.com/dav/")
        setupVm.saveAndSync()

        val afterSetupSync = withTimeout(5_000) {
            setupVm.uiState.first { !it.isSavingAndSyncing && it.errorMessage != null }
        }
        assertThat(afterSetupSync.errorMessage)
            .isEqualTo("Failed syncing with CalDAV server. (ro)")

        val onboardingVm = createTrackedViewModel {
            OnboardingViewModel(
                settingsRepository = container.settingsRepository,
                calDavClient = container.calDavClient,
                dmfsTasksBridge = container.dmfsTasksBridge,
                wearDataLayerClient = container.wearDataLayerClient,
                syncCoordinator = failingCoordinator,
                reminderScheduler = container.reminderScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
            )
        }
        onboardingVm.selectMode(SyncMode.DIRECT_CALDAV)
        onboardingVm.updateServerUrl("https://cal.example.com/dav/")
        onboardingVm.saveSyncAndAdvance()

        val afterOnboardingSync = withTimeout(5_000) {
            onboardingVm.uiState.first { !it.isSavingSync && it.step == OnboardingStep.PERMISSIONS }
        }
        assertThat(afterOnboardingSync.errorMessage)
            .isEqualTo("Saved configuration, but initial sync failed: Initial sync failed. (ro)")
    }

    @Test
    fun syncSetupAndOnboarding_bindDiscoveryToAccount_andPersistAfterSave(): Unit = runBlocking {
        val serverA = serverRule.server.url("/davA/").toString()
        val serverB = serverRule.server.url("/davB/").toString()
        val discoveryGate = CompletableDeferred<Unit>()
        val discoveryStarted = CompletableDeferred<Unit>()
        var failLoad = true
        val flakySettings = object : SettingsRepository by container.settingsRepository {
            override suspend fun getSyncConfig(): SyncConfig {
                if (failLoad) throw java.io.IOException("Load boom")
                return container.settingsRepository.getSyncConfig()
            }
        }
        serverRule.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                val path = request.target
                return if (path.startsWith("/davA/")) {
                    discoveryStarted.complete(Unit)
                    runBlocking { discoveryGate.await() }
                    MockResponse.Builder()
                        .code(207)
                        .addHeader("Content-Type", "application/xml; charset=utf-8")
                        .body(
                            """<?xml version="1.0" encoding="utf-8"?>
<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
  <D:response>
    <D:href>/davA/tasks/</D:href>
    <D:propstat>
      <D:prop>
        <D:displayname>Tasks A</D:displayname>
        <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
        <C:supported-calendar-component-set><C:comp name="VTODO"/></C:supported-calendar-component-set>
      </D:prop>
      <D:status>HTTP/1.1 200 OK</D:status>
    </D:propstat>
  </D:response>
</D:multistatus>""",
                        )
                        .build()
                } else {
                    MockResponse.Builder()
                        .code(207)
                        .addHeader("Content-Type", "application/xml; charset=utf-8")
                        .body(
                            """<?xml version="1.0" encoding="utf-8"?>
<D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
  <D:response>
    <D:href>/davB/tasks/</D:href>
    <D:propstat>
      <D:prop>
        <D:displayname>Tasks B</D:displayname>
        <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
        <C:supported-calendar-component-set><C:comp name="VTODO"/></C:supported-calendar-component-set>
      </D:prop>
      <D:status>HTTP/1.1 200 OK</D:status>
    </D:propstat>
  </D:response>
</D:multistatus>""",
                        )
                        .build()
                }
            }
        }

        // Load failure must keep isInitialized=false and block saveAndSync
        val failedVm = createTrackedViewModel {
            SyncSetupViewModel(
                settingsRepository = flakySettings,
                taskRepository = container.taskRepository,
                calDavClient = container.calDavClient,
                dmfsTasksBridge = container.dmfsTasksBridge,
                wearDataLayerClient = container.wearDataLayerClient,
                syncCoordinator = RecordingSyncCoordinator(),
                ioDispatcher = Dispatchers.IO,
            )
        }
        withTimeout(5_000) { failedVm.uiState.first { it.isLoaded } }
        assertThat(failedVm.uiState.value.isInitialized).isFalse()
        failedVm.saveAndSync()
        assertThat(failedVm.uiState.value.isSavingAndSyncing).isFalse()

        // Account change during in-flight discovery invalidates stale result
        failLoad = false
        val setupVm = createTrackedViewModel {
            SyncSetupViewModel(
                settingsRepository = container.settingsRepository,
                taskRepository = container.taskRepository,
                calDavClient = container.calDavClient,
                dmfsTasksBridge = container.dmfsTasksBridge,
                wearDataLayerClient = container.wearDataLayerClient,
                syncCoordinator = RecordingSyncCoordinator(),
                ioDispatcher = Dispatchers.IO,
                reminderScheduler = container.reminderScheduler,
            )
        }
        withTimeout(5_000) { setupVm.uiState.first { it.isInitialized } }
        setupVm.selectMode(SyncMode.DIRECT_CALDAV)
        setupVm.updateServerUrl(serverA)
        setupVm.updateUsername("alice")
        setupVm.discoverDirectories()
        withTimeout(5_000) { discoveryStarted.await() }
        setupVm.updateServerUrl(serverB)
        discoveryGate.complete(Unit)
        withTimeout(5_000) { setupVm.uiState.first { !it.isDiscovering } }
        assertThat(setupVm.uiState.value.discoveredDirectories).isEmpty()
        assertThat(setupVm.uiState.value.selectedCollectionUrls).isEmpty()

        // Discover on serverB -> saveAndSync persists directories for serverB
        setupVm.discoverDirectories()
        withTimeout(5_000) {
            setupVm.uiState.first { !it.isDiscovering && it.discoveredDirectories.isNotEmpty() }
        }
        assertThat(setupVm.uiState.value.discoveredDirectories.single().displayName).isEqualTo("Tasks B")
        setupVm.saveAndSync()
        withTimeout(5_000) { setupVm.uiState.first { !it.isSavingAndSyncing && it.statusMessage != null } }
        assertThat(container.settingsRepository.observeDirectories().first().map { it.displayName })
            .containsExactly("Tasks B")
    }

    @Test
    fun syncSetup_switchingFromBridgeToOfflineOrFailedCalDav_reschedulesReminders(): Unit = runBlocking {
        val baseNow = java.time.Instant.parse("2026-12-03T10:00:00Z")
        var syncCallCount = 0
        val failingCoordinator = object : SyncCoordinator {
            override suspend fun syncNow(trigger: SyncTrigger): SyncOutcome {
                syncCallCount++
                return SyncOutcome.Failure("Offline server", retryable = true)
            }
            override fun schedulePeriodicSync(intervalMinutes: Int) = Unit
            override fun cancelPeriodicSync() = Unit
        }
        val recordedScheduleSizes = mutableListOf<Int>()
        val recordingScheduler = object : org.aralozkaya.weardocompanion.feature.alerts.ReminderScheduler by container.reminderScheduler {
            override suspend fun syncSchedules(tasks: List<TodoTask>) {
                recordedScheduleSizes += tasks.size
            }
        }
        container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "bridge-switch-1",
                uid = "uid-bridge-switch-1",
                collectionId = "local",
                summary = "Local task",
                due = baseNow.plusSeconds(3600),
            ),
        )
        container.settingsRepository.updateSyncConfig { SyncConfig(mode = SyncMode.DAVX5_PROVIDER) }

        val vm = createTrackedViewModel {
            SyncSetupViewModel(
                settingsRepository = container.settingsRepository,
                taskRepository = container.taskRepository,
                calDavClient = container.calDavClient,
                dmfsTasksBridge = container.dmfsTasksBridge,
                wearDataLayerClient = container.wearDataLayerClient,
                syncCoordinator = failingCoordinator,
                ioDispatcher = Dispatchers.IO,
                reminderScheduler = recordingScheduler,
            )
        }
        withTimeout(5_000) { vm.uiState.first { it.isInitialized } }
        vm.selectMode(SyncMode.LOCAL_ONLY)
        vm.saveAndSync()
        withTimeout(5_000) { vm.uiState.first { !it.isSavingAndSyncing && it.statusMessage != null } }
        assertThat(recordedScheduleSizes).containsExactly(1)

        recordedScheduleSizes.clear()
        vm.selectMode(SyncMode.DIRECT_CALDAV)
        vm.updateServerUrl("https://cal.example.com/dav/")
        vm.saveAndSync()
        withTimeout(5_000) { vm.uiState.first { !it.isSavingAndSyncing && it.errorMessage != null } }
        assertThat(syncCallCount).isEqualTo(1)
        assertThat(recordedScheduleSizes).containsExactly(1)
    }

    @Test
    fun settingsViewModel_epochClearPreservesNewerStatus_andImportIcsUsesLocalOfflineAndRejectsBridge(): Unit =
        runBlocking {
            val icsFile = File(tempFolder.root, "offline_import.ics").apply {
                writeText(
                    """
                    BEGIN:VCALENDAR
                    VERSION:2.0
                    PRODID:-//Test//EN
                    BEGIN:VTODO
                    UID:uid-offline-imp-1
                    DTSTAMP:20261203T100000Z
                    SUMMARY:Offline Imported
                    STATUS:NEEDS-ACTION
                    END:VTODO
                    END:VCALENDAR
                    """.trimIndent(),
                )
            }
            // Stale selectedCollectionUrls left over after switching to LOCAL_ONLY
            container.settingsRepository.updateSyncConfig {
                SyncConfig(
                    mode = SyncMode.LOCAL_ONLY,
                    selectedCollectionUrls = listOf("https://old.example.com/dav/tasks/"),
                )
            }
            val vm = createTrackedViewModel {
                SettingsViewModel(
                    settingsRepository = container.settingsRepository,
                    taskRepository = container.taskRepository,
                    icsFileService = container.icsFileService,
                    reminderScheduler = container.reminderScheduler,
                    watchInstallCoordinator = container.watchInstallCoordinator,
                    ioDispatcher = Dispatchers.IO,
                )
            }
            val collector = launch(Dispatchers.Main.immediate) { vm.uiState.collect {} }
            try {
                vm.importIcs(Uri.fromFile(icsFile))
                val afterImport = withTimeout(5_000) {
                    vm.uiState.first { it.statusMessage?.startsWith("Imported ") == true }
                }
                val firstEpoch = afterImport.statusMessageEpoch
                val imported = container.taskRepository.observeTasks(org.aralozkaya.weardo.shared.model.TaskFilter(includeCompleted = true))
                    .first().single { it.uid == "uid-offline-imp-1" }
                assertThat(imported.collectionId).isEqualTo("local")

                // Export produces a newer epoch -> clearing firstEpoch must NOT clear export status
                val exportFile = File(tempFolder.root, "export_check.ics")
                vm.exportIcs(Uri.fromFile(exportFile))
                val afterExport = withTimeout(5_000) {
                    vm.uiState.first { it.statusMessage?.startsWith("Exported ") == true }
                }
                vm.clearStatusMessage(firstEpoch)
                assertThat(vm.uiState.value.statusMessage).isEqualTo(afterExport.statusMessage)
                vm.clearStatusMessage(afterExport.statusMessageEpoch)
                withTimeout(5_000) { vm.uiState.first { it.statusMessage == null } }

                // Bridge mode rejects importIcs at entry
                container.settingsRepository.updateSyncConfig { SyncConfig(mode = SyncMode.DAVX5_PROVIDER) }
                val icsFile2 = File(tempFolder.root, "bridge_blocked.ics").apply {
                    writeText(icsFile.readText().replace("uid-offline-imp-1", "uid-bridge-blocked-1"))
                }
                vm.importIcs(Uri.fromFile(icsFile2))
                withTimeout(5_000) {
                    vm.uiState.first { it.statusMessage?.contains("disabled in DAVx⁵") == true }
                }
        assertThat(
            container.taskRepository.observeTasks(org.aralozkaya.weardo.shared.model.TaskFilter(includeCompleted = true))
                .first().map { it.uid },
        ).doesNotContain("uid-bridge-blocked-1")
            } finally {
                collector.cancel()
            }
        }

    @Test
    fun onboardingViewModel_switchingToOffline_restoresPhoneReminders(): Unit = runBlocking {
        val scheduledSizes = mutableListOf<Int>()
        val recordingScheduler = object : org.aralozkaya.weardocompanion.feature.alerts.ReminderScheduler by container.reminderScheduler {
            override suspend fun syncSchedules(tasks: List<TodoTask>) {
                scheduledSizes += tasks.size
            }
        }
        container.taskRepository.upsertLocalTask(
            TodoTask(
                id = "onb-rem-1",
                uid = "uid-onb-rem-1",
                collectionId = "local",
                summary = "Retained task",
                due = java.time.Instant.parse("2026-12-03T12:00:00Z"),
            ),
        )
        val vm = createTrackedViewModel {
            OnboardingViewModel(
                settingsRepository = container.settingsRepository,
                calDavClient = container.calDavClient,
                dmfsTasksBridge = container.dmfsTasksBridge,
                wearDataLayerClient = container.wearDataLayerClient,
                syncCoordinator = RecordingSyncCoordinator(),
                reminderScheduler = recordingScheduler,
                watchInstallCoordinator = container.watchInstallCoordinator,
                ioDispatcher = Dispatchers.IO,
                taskRepository = container.taskRepository,
            )
        }
        vm.selectMode(SyncMode.LOCAL_ONLY)
        vm.saveSyncAndAdvance()
        withTimeout(5_000) { vm.uiState.first { it.step == OnboardingStep.PERMISSIONS && !it.isSavingSync } }
        assertThat(scheduledSizes).containsExactly(1)
    }
}
