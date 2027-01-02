package org.aralozkaya.weardo.e2e.harness

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.aralozkaya.weardo.shared.data.db.WearDoDatabase
import org.aralozkaya.weardo.shared.data.repository.DataStoreSettingsRepository
import org.aralozkaya.weardo.shared.data.repository.InMemoryCredentialStore
import org.aralozkaya.weardo.shared.data.repository.RoomTaskRepository
import org.aralozkaya.weardo.shared.data.repository.SettingsRepository
import org.aralozkaya.weardo.shared.data.repository.TaskRepository
import org.junit.rules.ExternalResource
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

/**
 * JUnit4 [ExternalResource] provisioning an isolated in-memory [WearDoDatabase],
 * isolated [PreferenceDataStoreFactory] file inside a [TemporaryFolder],
 * [InMemoryCredentialStore], [RoomTaskRepository], and [DataStoreSettingsRepository].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class InMemoryE2eStorageRule(
    val dispatcher: CoroutineDispatcher = UnconfinedTestDispatcher(),
    var clockNow: () -> Instant = { VTodoFixtureFactory.DEFAULT_NOW },
) : ExternalResource() {

    val tempFolder = TemporaryFolder()

    lateinit var context: Context
        private set
    lateinit var database: WearDoDatabase
        private set
    lateinit var dataStoreFile: File
        private set
    lateinit var dataStore: DataStore<Preferences>
        private set
    lateinit var credentialStore: InMemoryCredentialStore
        private set
    lateinit var taskRepository: TaskRepository
        private set
    lateinit var settingsRepository: SettingsRepository
        private set

    private lateinit var dataStoreJob: Job
    private lateinit var dataStoreScope: CoroutineScope

    fun start() = before()

    fun stop() = after()

    override fun before() {
        tempFolder.create()
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, WearDoDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dataStoreFile = File(tempFolder.newFolder("datastore"), "weardo_settings.preferences_pb")
        credentialStore = InMemoryCredentialStore()
        openDataStore()
        taskRepository = RoomTaskRepository(
            database = database,
            ioDispatcher = dispatcher,
            clockNow = { clockNow() },
        )
        settingsRepository = newSettingsRepositoryInstance()
    }

    override fun after() {
        runCatching {
            runBlocking {
                if (::dataStoreJob.isInitialized) {
                    dataStoreJob.cancelAndJoin()
                }
            }
        }
        runCatching {
            if (::database.isInitialized) {
                database.close()
            }
        }
        runCatching {
            tempFolder.delete()
        }
    }

    fun newSettingsRepositoryInstance(): SettingsRepository =
        DataStoreSettingsRepository(
            preferencesDataStore = dataStore,
            credentialStore = credentialStore,
            directoryDao = database.directoryDao(),
            ioDispatcher = dispatcher,
        )

    /**
     * Cancels and joins the active DataStore scope, then opens a fresh DataStore instance
     * backed by the same [dataStoreFile] to simulate an app restart without violating
     * DataStore's single-active-instance-per-file invariant.
     */
    suspend fun recreateSettingsRepositoryAcrossRestart(): SettingsRepository {
        dataStoreJob.cancelAndJoin()
        openDataStore()
        settingsRepository = newSettingsRepositoryInstance()
        return settingsRepository
    }

    private fun openDataStore() {
        val job = SupervisorJob()
        dataStoreJob = job
        dataStoreScope = CoroutineScope(dispatcher + job)
        dataStore = PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { dataStoreFile },
        )
    }
}
