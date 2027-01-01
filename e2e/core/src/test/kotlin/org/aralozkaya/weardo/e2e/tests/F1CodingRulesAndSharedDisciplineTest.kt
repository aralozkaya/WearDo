package org.aralozkaya.weardo.e2e.tests

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.aralozkaya.weardo.e2e.harness.FakeCalDavServer
import org.aralozkaya.weardo.e2e.harness.RepoInspectionHelper
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.data.db.WearDoDatabase
import org.aralozkaya.weardo.shared.data.repository.DataStoreSettingsRepository
import org.aralozkaya.weardo.shared.data.repository.InMemoryCredentialStore
import org.aralozkaya.weardo.shared.data.repository.RoomTaskRepository
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.sync.DefaultSyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * F1: Persistent Coding Rules & Shared Utility Discipline (T1-F1-01..06, T2-F1-01..06).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class F1CodingRulesAndSharedDisciplineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun t1_f1_01_agentsMdExistsAndDocumentsAllRequiredRuleAreas() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val agentsMd = RepoInspectionHelper.requireAgentsMd(repoRoot)

        assertThat(agentsMd).contains("## 1. Toolchain & Gradle Build Rules")
        assertThat(agentsMd).contains("## 2. Module Boundaries & Shared-Utility Extraction")
        assertThat(agentsMd).contains("## 3. Jetpack Compose & Material 3 Expressive Rules")
        assertThat(agentsMd).contains("## 4. Offline-First Storage, Outbox & CalDAV `VTODO` Invariants")
        assertThat(agentsMd).contains("## 5. Third-Party Licensing & Attribution Rules")
        assertThat(agentsMd).contains("## 6. Testing & Verification Rules")
        assertThat(agentsMd).contains(":shared:model")
        assertThat(agentsMd).contains(":shared:caldav")
        assertThat(agentsMd).contains(":shared:data")
        assertThat(agentsMd).contains(":shared:sync")
        assertThat(agentsMd).contains("JAVA_HOME")
    }

    @Test
    fun t1_f1_02_appsLinkSharedModulesAndDoNotDuplicateCalDavClasses() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val settings = RepoInspectionHelper.parseSettingsModules(repoRoot)
        val mobileModules = settings.modules.filterKeys { it == ":mobile" || it.startsWith(":mobile:") }
        val wearModules = settings.modules.filterKeys { it == ":wear" || it.startsWith(":wear:") }
        assertThat(mobileModules).containsKey(":mobile")
        assertThat(wearModules).containsKey(":wear")

        fun assertLinksAllShared(script: String, modulePath: String) {
            assertThat(script).contains("""project(":shared:model")""")
            assertThat(script).contains("""project(":shared:caldav")""")
            assertThat(script).contains("""project(":shared:data")""")
            assertThat(script).contains("""project(":shared:sync")""")
            assertThat(modulePath).isNotEmpty()
        }

        // Verify phone app/feature linkage (either direct :shared:* or via :mobile:feature)
        val mobileFeature = mobileModules[":mobile:feature"]
        val mobileScript = File(mobileModules.getValue(":mobile").projectDir, "build.gradle.kts").readText(Charsets.UTF_8)
        if (mobileFeature != null) {
            val featureScript = File(mobileFeature.projectDir, "build.gradle.kts").readText(Charsets.UTF_8)
            assertLinksAllShared(featureScript, ":mobile:feature")
            val linksFeatureOrShared = mobileScript.contains("""project(":mobile:feature")""") ||
                mobileScript.contains("""project(":shared:sync")""")
            assertThat(linksFeatureOrShared).isTrue()
        } else {
            assertLinksAllShared(mobileScript, ":mobile")
        }

        // Verify watch app/feature linkage (either direct :shared:* or via :wear:feature)
        val wearFeature = wearModules[":wear:feature"]
        val wearScript = File(wearModules.getValue(":wear").projectDir, "build.gradle.kts").readText(Charsets.UTF_8)
        if (wearFeature != null) {
            val featureScript = File(wearFeature.projectDir, "build.gradle.kts").readText(Charsets.UTF_8)
            assertLinksAllShared(featureScript, ":wear:feature")
            val linksFeatureOrShared = wearScript.contains("""project(":wear:feature")""") ||
                wearScript.contains("""project(":shared:sync")""")
            assertThat(linksFeatureOrShared).isTrue()
        } else {
            assertLinksAllShared(wearScript, ":wear")
        }

        val allAppAndFeatureSources = (mobileModules.values + wearModules.values).flatMap { module ->
            RepoInspectionHelper.scanSourceFiles(File(module.projectDir, "src"))
        }
        assertThat(allAppAndFeatureSources).isNotEmpty()
        val duplicateDefs = allAppAndFeatureSources.filter { file ->
            val text = file.readText(Charsets.UTF_8)
            text.contains(Regex("""\b(class|object)\s+(IcsCodec|CalDavClient)\b"""))
        }
        assertThat(duplicateDefs).isEmpty()
    }

    @Test
    fun t1_f1_03_sharedModelAndCalDavArePureKotlinJvmWithoutAndroidImports() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val settings = RepoInspectionHelper.parseSettingsModules(repoRoot)

        for (modulePath in listOf(":shared:model", ":shared:caldav")) {
            val moduleDir = settings.modules.getValue(modulePath).projectDir
            val buildScript = File(moduleDir, "build.gradle.kts").readText(Charsets.UTF_8)
            assertThat(buildScript).contains("libs.plugins.kotlin.jvm")
            assertThat(buildScript).doesNotContain("com.android.")
            assertThat(buildScript).doesNotContain("libs.plugins.android")

            val mainSources = RepoInspectionHelper.scanSourceFiles(File(moduleDir, "src/main"))
            assertThat(mainSources).isNotEmpty()
            for (src in mainSources) {
                val androidImports = RepoInspectionHelper.findImports(src)
                    .filter { it.startsWith("android.") || it.startsWith("androidx.") }
                assertThat(androidImports).isEmpty()
            }
        }
    }

    @Test
    fun t1_f1_04_agentsMdDocumentsComposeM3ExpressiveAndUdfTestabilityRules() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val agentsMd = RepoInspectionHelper.requireAgentsMd(repoRoot)

        assertThat(agentsMd).contains("MaterialExpressiveTheme")
        assertThat(agentsMd).contains("MotionScheme.expressive()")
        assertThat(agentsMd).contains("Unidirectional Data Flow (UDF)")
        assertThat(agentsMd).contains("CoroutineDispatcher")
        assertThat(agentsMd).contains("""Modifier.testTag("...")""")
    }

    @Test
    fun t1_f1_05_agentsMdDocumentsOfflineOutboxAndCalDavSyncInvariants() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val agentsMd = RepoInspectionHelper.requireAgentsMd(repoRoot)

        assertThat(agentsMd).contains("PendingMutationEntity")
        assertThat(agentsMd).contains("expectedEtag")
        assertThat(agentsMd).contains("If-Match")
        assertThat(agentsMd).contains("412 Precondition Failed")
        assertThat(agentsMd).contains("SyncState.CONFLICT")
        assertThat(agentsMd).contains("allow empty `VTODO`-capable collections without error")
    }

    @Test
    fun t1_f1_06_agentsMdDocumentsWindowsJbrAndAgp9BuiltInKotlin() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val agentsMd = RepoInspectionHelper.requireAgentsMd(repoRoot)

        assertThat(agentsMd).contains("""C:\Program Files\Android\Android Studio\jbr""")
        assertThat(agentsMd).contains("AGP 9.5.3 Built-in Kotlin")
        assertThat(agentsMd).contains("org.jetbrains.kotlin.android")
        assertThat(agentsMd).contains("org.jetbrains.kotlin.plugin.compose")
    }

    @Test
    fun t2_f1_01_noDuplicatedVtodoOrCalDavXmlBuildersOutsideSharedCaldav() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val settings = RepoInspectionHelper.parseSettingsModules(repoRoot)

        val nonCaldavModules = settings.modules.filterKeys { path ->
            path != ":shared:caldav" && path != ":e2e" && !path.startsWith(":e2e:")
        }
        assertThat(nonCaldavModules.keys).containsAtLeast(":shared:model", ":shared:data", ":shared:sync", ":mobile", ":mobile:feature", ":wear")
        val nonCaldavMainDirs = nonCaldavModules.values.map { File(it.projectDir, "src/main") }

        val offenders = mutableListOf<String>()
        for (dir in nonCaldavMainDirs) {
            for (src in RepoInspectionHelper.scanSourceFiles(dir)) {
                val content = src.readText(Charsets.UTF_8)
                if (content.contains("BEGIN:VTODO") ||
                    content.contains("<C:calendar-query") ||
                    content.contains("<D:propfind")
                ) {
                    offenders += src.absolutePath
                }
            }
        }
        assertThat(offenders).isEmpty()
    }

    @Test
    fun t2_f1_02_noForbiddenAndroidImportsInPureJvmMainOrTestSources() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val settings = RepoInspectionHelper.parseSettingsModules(repoRoot)

        for (modulePath in listOf(":shared:model", ":shared:caldav")) {
            val moduleDir = settings.modules.getValue(modulePath).projectDir
            val allSources = RepoInspectionHelper.scanSourceFiles(File(moduleDir, "src"))
            assertThat(allSources).isNotEmpty()
            for (src in allSources) {
                val forbidden = RepoInspectionHelper.findImports(src)
                    .filter { it.startsWith("android.") || it.startsWith("androidx.") }
                assertThat(forbidden).isEmpty()
            }
        }
    }

    @Test
    fun t2_f1_03_wearMainSourcesDoNotImportPhoneMaterial3Components() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val settings = RepoInspectionHelper.parseSettingsModules(repoRoot)
        val wearModules = settings.modules.filterKeys { it == ":wear" || it.startsWith(":wear:") }
        assertThat(wearModules).containsKey(":wear")
        val wearFiles = wearModules.values.flatMap { module ->
            RepoInspectionHelper.scanSourceFiles(File(module.projectDir, "src/main"))
        }

        val forbiddenPhoneM3 = setOf(
            "androidx.compose.material3.Scaffold",
            "androidx.compose.material3.Button",
            "androidx.compose.material3.FloatingActionButton",
            "androidx.compose.material3.TopAppBar",
        )
        for (file in wearFiles) {
            val imports = RepoInspectionHelper.findImports(file)
            assertThat(imports.filter { it in forbiddenPhoneM3 }).isEmpty()
        }
    }

    @Test
    fun t2_f1_04_missingAgentsMdFailsValidatorLoudly() {
        val syntheticRepo = tempFolder.newFolder("missing_agents_repo")
        File(syntheticRepo, "settings.gradle.kts").writeText("""rootProject.name = "Synthetic"""")

        val failure = runCatching { RepoInspectionHelper.requireAgentsMd(syntheticRepo) }.exceptionOrNull()
        assertThat(failure).isInstanceOf(IllegalArgumentException::class.java)
        assertThat(failure?.message).contains("AGENTS.md")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun t2_f1_05_asyncSyncContractsCompleteDeterministicallyUnderVirtualClock() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, WearDoDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val dsJob = SupervisorJob()
        val dsScope = CoroutineScope(dispatcher + dsJob)
        val dsFile = File(tempFolder.newFolder("f1_virtual_ds"), "settings.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = dsScope, produceFile = { dsFile })

        try {
            FakeCalDavServer().use { server ->
                server.start()
                server.configureStandardNextcloudCollections()
                val task = VTodoFixtureFactory.minimalTask(uid = "virtual-clock-task")
                server.seedTask("/dav/calendars/alice/tasks-only/", task)

                val taskRepo = RoomTaskRepository(
                    database = database,
                    ioDispatcher = dispatcher,
                    clockNow = { VTodoFixtureFactory.DEFAULT_NOW },
                )
                val settingsRepo = DataStoreSettingsRepository(
                    preferencesDataStore = dataStore,
                    credentialStore = InMemoryCredentialStore(),
                    directoryDao = database.directoryDao(),
                    ioDispatcher = dispatcher,
                )
                settingsRepo.updateSyncConfig {
                    it.copy(
                        mode = SyncMode.DIRECT_CALDAV,
                        serverUrl = server.wellKnownUrl(),
                        username = "alice",
                        password = "secret",
                        selectedCollectionUrls = listOf(server.url("/dav/calendars/alice/tasks-only/")),
                    )
                }

                val coordinator = DefaultSyncCoordinator(
                    taskRepository = taskRepo,
                    settingsRepository = settingsRepo,
                    calDavClient = CalDavClient(ioDispatcher = dispatcher, allowInsecureHttp = true),
                    ioDispatcher = dispatcher,
                )

                // Exercise virtual-clock delay alongside real DefaultSyncCoordinator + CalDavClient
                delay(2_000L)
                val outcome = coordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
                assertThat(outcome).isInstanceOf(SyncOutcome.Success::class.java)
                val success = outcome as SyncOutcome.Success
                assertThat(success.pulledTasks).isEqualTo(1)
                assertThat(testScheduler.currentTime).isEqualTo(2_000L)

                val stored = taskRepo.observeTasks().first()
                assertThat(stored.map { it.uid }).containsExactly("virtual-clock-task")
            }
        } finally {
            dsJob.cancelAndJoin()
            database.close()
        }
    }

    @Test
    fun t2_f1_06_teamworkMetadataFolderDoesNotExistInsideRepoWorkingDirectory() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val process = ProcessBuilder("git", "ls-files", "--", ".agents", ".agents/teamwork")
            .directory(repoRoot)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
        val exitCode = process.waitFor()
        assertThat(exitCode).isEqualTo(0)
        assertThat(output).isEmpty()
    }
}
