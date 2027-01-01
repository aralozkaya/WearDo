package org.aralozkaya.weardo.e2e.crossapp.tests

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.aralozkaya.weardo.e2e.crossapp.harness.DeviceStorageStack
import org.aralozkaya.weardo.e2e.harness.FakeWearDataLayerHarness
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.model.CalDavCredentials
import org.aralozkaya.weardo.shared.model.ReminderAction
import org.aralozkaya.weardo.shared.model.ReminderRelation
import org.aralozkaya.weardo.shared.model.SyncConfig
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.SyncState
import org.aralozkaya.weardo.shared.model.TaskFilter
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.DefaultSyncCoordinator
import org.aralozkaya.weardo.shared.sync.SyncOutcome
import org.aralozkaya.weardo.shared.sync.SyncTrigger
import org.aralozkaya.weardo.shared.sync.WorkManagerSyncScheduler
import org.junit.After
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.util.UUID

/**
 * Live CalDAV end-to-end verification gated behind `-Dweardo.liveCaldavTest=true`.
 *
 * Security invariant: reads credentials in-process from `C:\Users\Aral\Downloads\.env`
 * (or `-Dweardo.liveCaldavEnvFile`) and NEVER prints, logs, or embeds any credential, URL,
 * or pre-existing server task data.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class LiveCalDavRoundTripTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var phoneStorage: DeviceStorageStack
    private lateinit var watchStorage: DeviceStorageStack
    private lateinit var dataLayer: FakeWearDataLayerHarness
    private lateinit var calDavClient: CalDavClient
    private lateinit var phoneCoordinator: DefaultSyncCoordinator
    private lateinit var watchCoordinator: DefaultSyncCoordinator

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().build(),
        )
        val io = Dispatchers.IO
        dataLayer = FakeWearDataLayerHarness()
        dataLayer.addNode("watch-1", "Pixel Watch", watchAppInstalled = true)
        calDavClient = CalDavClient(ioDispatcher = io)
        val workScheduler = WorkManagerSyncScheduler(context)

        phoneStorage = DeviceStorageStack(
            context = context,
            tempDir = tempFolder.newFolder("live_phone_ds"),
            fileName = "live_phone.preferences_pb",
            dispatcher = io,
            clockNow = { Instant.now() },
        )
        watchStorage = DeviceStorageStack(
            context = context,
            tempDir = tempFolder.newFolder("live_watch_ds"),
            fileName = "live_watch.preferences_pb",
            dispatcher = io,
            clockNow = { Instant.now() },
        )

        phoneCoordinator = DefaultSyncCoordinator(
            taskRepository = phoneStorage.taskRepository,
            settingsRepository = phoneStorage.settingsRepository,
            calDavClient = calDavClient,
            dmfsTasksBridge = null,
            wearDataLayerClient = dataLayer.asWearDataLayerClient(),
            workScheduler = workScheduler,
            ioDispatcher = io,
            enableOutboundRelay = true,
        )
        watchCoordinator = DefaultSyncCoordinator(
            taskRepository = watchStorage.taskRepository,
            settingsRepository = watchStorage.settingsRepository,
            calDavClient = calDavClient,
            dmfsTasksBridge = null,
            wearDataLayerClient = dataLayer.asWearDataLayerClient(),
            workScheduler = workScheduler,
            ioDispatcher = io,
            enableOutboundRelay = false,
        )
    }

    @After
    fun tearDown() {
        runCatching { phoneStorage.close() }
        runCatching { watchStorage.close() }
        runCatching { dataLayer.reset() }
    }

    private fun loadLiveCredentials(): Pair<String, CalDavCredentials> {
        val liveEnabled = System.getProperty("weardo.liveCaldavTest") == "true" ||
            System.getenv("WEARDO_LIVE_CALDAV_TEST") == "true"
        Assume.assumeTrue(liveEnabled)
        val envPath = System.getProperty("weardo.liveCaldavEnvFile")
            ?: System.getenv("WEARDO_LIVE_CALDAV_ENV_FILE")
            ?: "C:\\Users\\Aral\\Downloads\\.env"
        val envFile = File(envPath)
        Assume.assumeTrue(envFile.isFile)
        val envMap = envFile.readLines()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
            }
            .toMap()
        val url = requireNotNull(envMap["caldav_url"]) { "Missing caldav_url" }
        val username = requireNotNull(envMap["caldav_username"]) { "Missing caldav_username" }
        val password = requireNotNull(envMap["caldav_password"]) { "Missing caldav_password" }
        return url to CalDavCredentials(username = username, password = password)
    }

    @Test
    fun liveCalDav_firstTimeSyncAndAllElevenFieldsCrudRoundTripAcrossPhoneAndWatch(): Unit = runBlocking {
        val (serverUrl, creds) = loadLiveCredentials()
        val runToken = UUID.randomUUID().toString().replace("-", "").take(8)
        val tmpPrefix = "weardo-e2e-tmp-$runToken-"

        // Step 1: First-time sync (discover VTODO collections, pull initial tasks via Phone & Watch)
        phoneStorage.settingsRepository.updateSyncConfig {
            SyncConfig(
                mode = SyncMode.DIRECT_CALDAV,
                serverUrl = serverUrl,
                username = creds.username,
                password = creds.password,
                selectedCollectionUrls = emptyList(),
            )
        }
        val phoneFirstSync = phoneCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertWithMessage("Phone first-time sync must succeed")
            .that(phoneFirstSync is SyncOutcome.Success)
            .isTrue()
        val phoneSuccess = phoneFirstSync as SyncOutcome.Success
        assertThat(phoneSuccess.syncedCollections).isAtLeast(1)
        assertThat(phoneSuccess.pushedMutations).isEqualTo(0)

        val discoveredDirs = phoneStorage.settingsRepository.observeDirectories().first()
            .filter { it.supportsVTodo }
        assertThat(discoveredDirs).isNotEmpty()
        val targetCollectionUrl = discoveredDirs.first().url
        val baselineUids = calDavClient.fetchTasks(targetCollectionUrl, creds).tasks.map { it.uid }.toSet()

        // Lock both devices onto targetCollectionUrl for deterministic Step 2 CRUD & verify Watch first sync
        val targetConfig = SyncConfig(
            mode = SyncMode.DIRECT_CALDAV,
            serverUrl = serverUrl,
            username = creds.username,
            password = creds.password,
            selectedCollectionUrls = listOf(targetCollectionUrl),
        )
        phoneStorage.settingsRepository.updateSyncConfig { targetConfig }
        watchStorage.settingsRepository.updateSyncConfig { targetConfig }

        dataLayer.reset()
        dataLayer.addNode("watch-1", "Pixel Watch", watchAppInstalled = true)
        val watchFirstSync = watchCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
        assertWithMessage("Watch first-time sync must succeed")
            .that(watchFirstSync is SyncOutcome.Success)
            .isTrue()
        assertWithMessage("Watch direct CalDAV sync must not emit outbound Data Layer relay")
            .that(dataLayer.sentPayloads)
            .isEmpty()

        val createdUids = linkedSetOf<String>()

        suspend fun syncAndVerify(
            actorName: String,
            coordinator: DefaultSyncCoordinator,
            uid: String,
            expectedChecks: (serverTask: TodoTask, peerTask: TodoTask) -> Unit,
        ) {
            val peerCoordinator = if (coordinator === phoneCoordinator) watchCoordinator else phoneCoordinator
            val peerStorage = if (coordinator === phoneCoordinator) watchStorage else phoneStorage

            dataLayer.reset()
            dataLayer.addNode("watch-1", "Pixel Watch", watchAppInstalled = true)
            val pushOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertWithMessage("$actorName push sync for $uid").that(pushOutcome is SyncOutcome.Success).isTrue()
            assertThat(dataLayer.sentPayloads).isEmpty()

            val serverTask = calDavClient.fetchTasks(targetCollectionUrl, creds).tasks
                .firstOrNull { it.uid == uid }
            assertWithMessage("Server fetch after $actorName sync for $uid").that(serverTask).isNotNull()
            assertThat(serverTask!!.etag).isNotNull()

            val pullOutcome = peerCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertWithMessage("Peer pull sync for $uid").that(pullOutcome is SyncOutcome.Success).isTrue()
            val peerTask = peerStorage.taskRepository.getTask(uid)
            assertWithMessage("Peer DB row for $uid").that(peerTask).isNotNull()
            assertThat(peerTask!!.syncState).isEqualTo(SyncState.SYNCED)
            expectedChecks(serverTask, peerTask)
        }

        suspend fun deleteAndVerifyAbsent(
            coordinator: DefaultSyncCoordinator,
            storage: DeviceStorageStack,
            uid: String,
        ) {
            storage.taskRepository.deleteLocalTask(uid)
            val delOutcome = coordinator.syncNow(SyncTrigger.LOCAL_MUTATION)
            assertWithMessage("Delete sync for $uid").that(delOutcome is SyncOutcome.Success).isTrue()
            assertThat(storage.taskRepository.getPendingOperations()).isEmpty()
            val remaining = calDavClient.fetchTasks(targetCollectionUrl, creds).tasks.any { it.uid == uid }
            assertWithMessage("Deleted task $uid must be absent from live server").that(remaining).isFalse()

            val peerCoordinator = if (coordinator === phoneCoordinator) watchCoordinator else phoneCoordinator
            val peerStorage = if (coordinator === phoneCoordinator) watchStorage else phoneStorage
            val peerDeleteSync = peerCoordinator.syncNow(SyncTrigger.MANUAL_PULL_TO_REFRESH)
            assertWithMessage("Peer delete pull sync for $uid").that(peerDeleteSync is SyncOutcome.Success).isTrue()
            assertThat(peerStorage.taskRepository.getTask(uid)).isNull()
            createdUids.remove(uid)
        }

        suspend fun runFieldRoundTrip(
            fieldName: String,
            useWatchActor: Boolean,
            initialTask: (uid: String) -> TodoTask,
            verifyInitial: (serverTask: TodoTask, peerTask: TodoTask) -> Unit,
            editedTask: (current: TodoTask) -> TodoTask,
            verifyEdited: (serverTask: TodoTask, peerTask: TodoTask) -> Unit,
        ) {
            val uid = "$tmpPrefix$fieldName"
            val storage = if (useWatchActor) watchStorage else phoneStorage
            val coordinator = if (useWatchActor) watchCoordinator else phoneCoordinator
            val actorName = if (useWatchActor) "Watch" else "Phone"

            createdUids += uid
            val created = storage.taskRepository.upsertLocalTask(initialTask(uid))
            syncAndVerify(actorName, coordinator, created.uid, verifyInitial)

            val latestLocal = storage.taskRepository.getTask(uid)!!
            storage.taskRepository.upsertLocalTask(editedTask(latestLocal))
            syncAndVerify(actorName, coordinator, uid, verifyEdited)

            deleteAndVerifyAbsent(coordinator, storage, uid)
        }

        var primaryFailure: Throwable? = null
        try {
            // 1. summary (Phone)
            runFieldRoundTrip(
                fieldName = "summary",
                useWatchActor = false,
                initialTask = { uid ->
                    TodoTask(
                        id = uid,
                        uid = uid,
                        collectionId = targetCollectionUrl,
                        summary = "WearDo Tmp Summary A $runToken",
                    )
                },
                verifyInitial = { srv, peer ->
                    assertThat(srv.summary).isEqualTo("WearDo Tmp Summary A $runToken")
                    assertThat(peer.summary).isEqualTo("WearDo Tmp Summary A $runToken")
                },
                editedTask = { cur -> cur.copy(summary = "WearDo Tmp Summary B $runToken") },
                verifyEdited = { srv, peer ->
                    assertThat(srv.summary).isEqualTo("WearDo Tmp Summary B $runToken")
                    assertThat(peer.summary).isEqualTo("WearDo Tmp Summary B $runToken")
                },
            )

            // 2. description (Watch)
            runFieldRoundTrip(
                fieldName = "description",
                useWatchActor = true,
                initialTask = { uid ->
                    TodoTask(
                        id = uid,
                        uid = uid,
                        collectionId = targetCollectionUrl,
                        summary = "Tmp Desc $runToken",
                        description = "Initial line 1\nInitial line 2",
                    )
                },
                verifyInitial = { srv, peer ->
                    assertThat(srv.description).isEqualTo("Initial line 1\nInitial line 2")
                    assertThat(peer.description).isEqualTo("Initial line 1\nInitial line 2")
                },
                editedTask = { cur -> cur.copy(description = "Updated description note") },
                verifyEdited = { srv, peer ->
                    assertThat(srv.description).isEqualTo("Updated description note")
                    assertThat(peer.description).isEqualTo("Updated description note")
                },
            )

            // 3. status (NEEDS_ACTION -> IN_PROCESS -> COMPLETED + completedAt -> reopen NEEDS_ACTION) (Phone)
            run {
                val uid = "${tmpPrefix}status"
                createdUids += uid
                val completedInstant = Instant.parse("2026-12-22T12:30:00Z")
                phoneStorage.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = uid,
                        uid = uid,
                        collectionId = targetCollectionUrl,
                        summary = "Tmp Status $runToken",
                        status = TaskStatus.NEEDS_ACTION,
                    ),
                )
                syncAndVerify("Phone", phoneCoordinator, uid) { srv, peer ->
                    assertThat(srv.status).isEqualTo(TaskStatus.NEEDS_ACTION)
                    assertThat(peer.status).isEqualTo(TaskStatus.NEEDS_ACTION)
                }

                val stepInProcess = phoneStorage.taskRepository.getTask(uid)!!.copy(status = TaskStatus.IN_PROCESS)
                phoneStorage.taskRepository.upsertLocalTask(stepInProcess)
                syncAndVerify("Phone", phoneCoordinator, uid) { srv, peer ->
                    assertThat(srv.status).isEqualTo(TaskStatus.IN_PROCESS)
                    assertThat(peer.status).isEqualTo(TaskStatus.IN_PROCESS)
                }

                val stepCompleted = phoneStorage.taskRepository.getTask(uid)!!.copy(
                    status = TaskStatus.COMPLETED,
                    percentComplete = 100,
                    completedAt = completedInstant,
                )
                phoneStorage.taskRepository.upsertLocalTask(stepCompleted)
                syncAndVerify("Phone", phoneCoordinator, uid) { srv, peer ->
                    assertThat(srv.status).isEqualTo(TaskStatus.COMPLETED)
                    assertThat(srv.completedAt).isEqualTo(completedInstant)
                    assertThat(peer.status).isEqualTo(TaskStatus.COMPLETED)
                    assertThat(peer.completedAt).isEqualTo(completedInstant)
                }

                val stepReopened = phoneStorage.taskRepository.getTask(uid)!!.copy(
                    status = TaskStatus.NEEDS_ACTION,
                    percentComplete = 0,
                    completedAt = null,
                )
                phoneStorage.taskRepository.upsertLocalTask(stepReopened)
                syncAndVerify("Phone", phoneCoordinator, uid) { srv, peer ->
                    assertThat(srv.status).isEqualTo(TaskStatus.NEEDS_ACTION)
                    assertThat(srv.completedAt).isNull()
                    assertThat(peer.status).isEqualTo(TaskStatus.NEEDS_ACTION)
                }

                deleteAndVerifyAbsent(phoneCoordinator, phoneStorage, uid)
            }

            // 4. priority (Watch)
            runFieldRoundTrip(
                fieldName = "priority",
                useWatchActor = true,
                initialTask = { uid ->
                    TodoTask(
                        id = uid,
                        uid = uid,
                        collectionId = targetCollectionUrl,
                        summary = "Tmp Priority $runToken",
                        priority = 1,
                    )
                },
                verifyInitial = { srv, peer ->
                    assertThat(srv.priority).isEqualTo(1)
                    assertThat(peer.priority).isEqualTo(1)
                },
                editedTask = { cur -> cur.copy(priority = 9) },
                verifyEdited = { srv, peer ->
                    assertThat(srv.priority).isEqualTo(9)
                    assertThat(peer.priority).isEqualTo(9)
                },
            )

            // 5. dtStart (Phone)
            val start1 = Instant.parse("2026-12-26T09:00:00Z")
            val start2 = Instant.parse("2026-12-27T14:30:00Z")
            runFieldRoundTrip(
                fieldName = "dtstart",
                useWatchActor = false,
                initialTask = { uid ->
                    TodoTask(
                        id = uid,
                        uid = uid,
                        collectionId = targetCollectionUrl,
                        summary = "Tmp DtStart $runToken",
                        dtStart = start1,
                    )
                },
                verifyInitial = { srv, peer ->
                    assertThat(srv.dtStart).isEqualTo(start1)
                    assertThat(peer.dtStart).isEqualTo(start1)
                },
                editedTask = { cur -> cur.copy(dtStart = start2) },
                verifyEdited = { srv, peer ->
                    assertThat(srv.dtStart).isEqualTo(start2)
                    assertThat(peer.dtStart).isEqualTo(start2)
                },
            )

            // 6. due (Watch)
            val due1 = Instant.parse("2026-12-28T17:00:00Z")
            val due2 = Instant.parse("2026-12-29T18:45:00Z")
            runFieldRoundTrip(
                fieldName = "due",
                useWatchActor = true,
                initialTask = { uid ->
                    TodoTask(
                        id = uid,
                        uid = uid,
                        collectionId = targetCollectionUrl,
                        summary = "Tmp Due $runToken",
                        due = due1,
                    )
                },
                verifyInitial = { srv, peer ->
                    assertThat(srv.due).isEqualTo(due1)
                    assertThat(peer.due).isEqualTo(due1)
                },
                editedTask = { cur -> cur.copy(due = due2) },
                verifyEdited = { srv, peer ->
                    assertThat(srv.due).isEqualTo(due2)
                    assertThat(peer.due).isEqualTo(due2)
                },
            )

            // 7. percentComplete (Phone)
            runFieldRoundTrip(
                fieldName = "percent",
                useWatchActor = false,
                initialTask = { uid ->
                    TodoTask(
                        id = uid,
                        uid = uid,
                        collectionId = targetCollectionUrl,
                        summary = "Tmp Percent $runToken",
                        percentComplete = 25,
                    )
                },
                verifyInitial = { srv, peer ->
                    assertThat(srv.percentComplete).isEqualTo(25)
                    assertThat(peer.percentComplete).isEqualTo(25)
                },
                editedTask = { cur -> cur.copy(percentComplete = 80) },
                verifyEdited = { srv, peer ->
                    assertThat(srv.percentComplete).isEqualTo(80)
                    assertThat(peer.percentComplete).isEqualTo(80)
                },
            )

            // 8. categories (Watch)
            runFieldRoundTrip(
                fieldName = "categories",
                useWatchActor = true,
                initialTask = { uid ->
                    TodoTask(
                        id = uid,
                        uid = uid,
                        collectionId = targetCollectionUrl,
                        summary = "Tmp Categories $runToken",
                        categories = listOf("Work", "Urgent"),
                    )
                },
                verifyInitial = { srv, peer ->
                    assertThat(srv.categories).containsExactly("Work", "Urgent")
                    assertThat(peer.categories).containsExactly("Work", "Urgent")
                },
                editedTask = { cur -> cur.copy(categories = listOf("Errands")) },
                verifyEdited = { srv, peer ->
                    assertThat(srv.categories).containsExactly("Errands")
                    assertThat(peer.categories).containsExactly("Errands")
                },
            )

            // 9. recurrenceRule (Phone)
            runFieldRoundTrip(
                fieldName = "rrule",
                useWatchActor = false,
                initialTask = { uid ->
                    TodoTask(
                        id = uid,
                        uid = uid,
                        collectionId = targetCollectionUrl,
                        summary = "Tmp RRule $runToken",
                        dtStart = start1,
                        recurrenceRule = "FREQ=WEEKLY;INTERVAL=1",
                    )
                },
                verifyInitial = { srv, peer ->
                    assertThat(srv.recurrenceRule).contains("FREQ=WEEKLY")
                    assertThat(peer.recurrenceRule).contains("FREQ=WEEKLY")
                },
                editedTask = { cur -> cur.copy(recurrenceRule = "FREQ=MONTHLY;COUNT=3") },
                verifyEdited = { srv, peer ->
                    assertThat(srv.recurrenceRule).contains("FREQ=MONTHLY")
                    assertThat(srv.recurrenceRule).contains("COUNT=3")
                    assertThat(peer.recurrenceRule).contains("FREQ=MONTHLY")
                    assertThat(peer.recurrenceRule).contains("COUNT=3")
                },
            )

            // 10. parentUid / RELATED-TO (Watch)
            run {
                val p1Uid = "${tmpPrefix}rel-p1"
                val p2Uid = "${tmpPrefix}rel-p2"
                val childUid = "${tmpPrefix}rel-child"
                createdUids += listOf(p1Uid, p2Uid, childUid)

                watchStorage.taskRepository.upsertLocalTask(
                    TodoTask(id = p1Uid, uid = p1Uid, collectionId = targetCollectionUrl, summary = "Tmp Parent 1 $runToken"),
                )
                watchStorage.taskRepository.upsertLocalTask(
                    TodoTask(id = p2Uid, uid = p2Uid, collectionId = targetCollectionUrl, summary = "Tmp Parent 2 $runToken"),
                )
                watchStorage.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = childUid,
                        uid = childUid,
                        collectionId = targetCollectionUrl,
                        summary = "Tmp Child $runToken",
                        parentUid = p1Uid,
                    ),
                )
                syncAndVerify("Watch", watchCoordinator, childUid) { srv, peer ->
                    assertThat(srv.parentUid).isEqualTo(p1Uid)
                    assertThat(peer.parentUid).isEqualTo(p1Uid)
                }

                val childEdit = watchStorage.taskRepository.getTask(childUid)!!.copy(parentUid = p2Uid)
                watchStorage.taskRepository.upsertLocalTask(childEdit)
                syncAndVerify("Watch", watchCoordinator, childUid) { srv, peer ->
                    assertThat(srv.parentUid).isEqualTo(p2Uid)
                    assertThat(peer.parentUid).isEqualTo(p2Uid)
                }

                deleteAndVerifyAbsent(watchCoordinator, watchStorage, childUid)
                deleteAndVerifyAbsent(watchCoordinator, watchStorage, p2Uid)
                deleteAndVerifyAbsent(watchCoordinator, watchStorage, p1Uid)
            }

            // 11. reminders / VALARM (relative -> edited relative/absolute) (Phone)
            run {
                val uid = "${tmpPrefix}reminders"
                createdUids += uid
                val rel1 = TaskReminder(
                    id = "$uid-r1",
                    offsetMinutes = -15,
                    relation = ReminderRelation.START,
                    action = ReminderAction.DISPLAY,
                    description = "15m before",
                )
                phoneStorage.taskRepository.upsertLocalTask(
                    TodoTask(
                        id = uid,
                        uid = uid,
                        collectionId = targetCollectionUrl,
                        summary = "Tmp Reminders $runToken",
                        dtStart = start1,
                        due = due1,
                        reminders = listOf(rel1),
                    ),
                )
                syncAndVerify("Phone", phoneCoordinator, uid) { srv, peer ->
                    assertThat(srv.reminders).hasSize(1)
                    assertThat(srv.reminders.single().offsetMinutes).isEqualTo(-15)
                    assertThat(srv.reminders.single().action).isEqualTo(ReminderAction.DISPLAY)
                    assertThat(peer.reminders).hasSize(1)
                    assertThat(peer.reminders.single().offsetMinutes).isEqualTo(-15)
                }

                val absTrigger = Instant.parse("2026-12-30T10:15:00Z")
                val rel2 = TaskReminder(
                    id = "$uid-r2",
                    offsetMinutes = -30,
                    relation = ReminderRelation.END,
                    action = ReminderAction.DISPLAY,
                    description = "30m before end",
                )
                val abs2 = TaskReminder(
                    id = "$uid-r3",
                    offsetMinutes = 0,
                    relation = ReminderRelation.START,
                    action = ReminderAction.DISPLAY,
                    triggerAt = absTrigger,
                    description = "Absolute alarm",
                )
                val updated = phoneStorage.taskRepository.getTask(uid)!!.copy(reminders = listOf(rel2, abs2))
                phoneStorage.taskRepository.upsertLocalTask(updated)
                syncAndVerify("Phone", phoneCoordinator, uid) { srv, peer ->
                    assertThat(srv.reminders).hasSize(2)
                    assertThat(srv.reminders.any { it.offsetMinutes == -30 && it.relation == ReminderRelation.END }).isTrue()
                    assertThat(srv.reminders.any { it.triggerAt == absTrigger }).isTrue()
                    assertThat(peer.reminders).hasSize(2)
                    assertThat(peer.reminders.any { it.offsetMinutes == -30 && it.relation == ReminderRelation.END }).isTrue()
                    assertThat(peer.reminders.any { it.triggerAt == absTrigger }).isTrue()
                }

                deleteAndVerifyAbsent(phoneCoordinator, phoneStorage, uid)
            }
        } catch (t: Throwable) {
            primaryFailure = t
            throw t
        } finally {
            // Step 3: Guaranteed cleanup of any temporary test tasks on live server
            val cleanupErrors = mutableListOf<String>()
            val fetchResult = runCatching {
                calDavClient.fetchTasks(targetCollectionUrl, creds).tasks
            }
            if (fetchResult.isFailure) {
                val err = fetchResult.exceptionOrNull()
                cleanupErrors += "Cleanup fetch failed (${err?.javaClass?.simpleName ?: "unknown"})"
            } else {
                val leftovers = fetchResult.getOrThrow().filter {
                    it.uid.startsWith(tmpPrefix) || it.uid in createdUids
                }
                for (leftover in leftovers) {
                    val deleteResult = runCatching {
                        val targetUrl = leftover.remoteHref?.takeIf { it.isNotBlank() }?.let { href ->
                            targetCollectionUrl.toHttpUrl().resolve(href)?.toString()
                        } ?: calDavClient.resolveTaskUrl(targetCollectionUrl.toHttpUrl(), leftover).toString()
                        calDavClient.deleteTask(targetUrl, leftover.etag, creds)
                    }
                    if (deleteResult.isFailure) {
                        val err = deleteResult.exceptionOrNull()
                        cleanupErrors += "Cleanup DELETE failed (${err?.javaClass?.simpleName ?: "unknown"})"
                    }
                }
            }

            // Post-cleanup verification: zero temporary tasks remain & exact baseline UID set restored
            val verifyResult = runCatching {
                calDavClient.fetchTasks(targetCollectionUrl, creds).tasks.map { it.uid }.toSet()
            }
            val finalUids = verifyResult.getOrNull()
            if (verifyResult.isFailure) {
                val err = verifyResult.exceptionOrNull()
                cleanupErrors += "Post-cleanup verify fetch failed (${err?.javaClass?.simpleName ?: "unknown"})"
            } else if (finalUids != null) {
                val tempCount = finalUids.count { it.startsWith(tmpPrefix) }
                if (tempCount > 0) {
                    cleanupErrors += "Post-cleanup found $tempCount leftover temporary task(s)"
                }
                if (finalUids != baselineUids) {
                    cleanupErrors += "Final UIDs must match baseline (baseline=${baselineUids.size}, final=${finalUids.size})"
                }
            }

            if (cleanupErrors.isNotEmpty()) {
                val cleanupException = AssertionError(cleanupErrors.joinToString("; "))
                if (primaryFailure != null) {
                    primaryFailure.addSuppressed(cleanupException)
                } else {
                    throw cleanupException
                }
            }
        }
        println("LIVE_E2E_ROUNDTRIP_PASSED collections=${discoveredDirs.size} baselineCount=${baselineUids.size} fieldsVerified=11")
    }
}
