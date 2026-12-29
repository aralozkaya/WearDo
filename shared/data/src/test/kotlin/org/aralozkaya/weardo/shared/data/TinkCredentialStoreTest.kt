package org.aralozkaya.weardo.shared.data

import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.aralozkaya.weardo.shared.data.repository.StoredCredentialsPayload
import org.aralozkaya.weardo.shared.data.repository.TinkCredentialStore
import org.aralozkaya.weardo.shared.model.CalDavCredentials
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.AccessDeniedException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class TinkCredentialStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val payloadSerializer = object : Serializer<StoredCredentialsPayload> {
        private val json = Json { ignoreUnknownKeys = true }
        override val defaultValue = StoredCredentialsPayload()
        override suspend fun readFrom(input: InputStream): StoredCredentialsPayload {
            val text = input.readBytes().toString(StandardCharsets.UTF_8)
            return if (text.isBlank()) defaultValue else json.decodeFromString(text)
        }

        override suspend fun writeTo(t: StoredCredentialsPayload, output: OutputStream) {
            output.write(json.encodeToString(t).toByteArray(StandardCharsets.UTF_8))
        }
    }

    @Test
    fun saveAndClearCredentials_retryTransientAccessDeniedException_andSerializeConcurrentWrites() = runBlocking {
        val backingStore = DataStoreFactory.create(
            serializer = payloadSerializer,
            produceFile = { File(tempFolder.newFolder(), "creds.pb") },
        )
        val remainingAccessDenied = AtomicInteger(2)
        val attempts = AtomicInteger(0)
        val activeWriters = AtomicInteger(0)
        val maxConcurrentWriters = AtomicInteger(0)

        val flakyStore = object : DataStore<StoredCredentialsPayload> {
            override val data: Flow<StoredCredentialsPayload> = backingStore.data

            override suspend fun updateData(
                transform: suspend (t: StoredCredentialsPayload) -> StoredCredentialsPayload,
            ): StoredCredentialsPayload {
                val active = activeWriters.incrementAndGet()
                maxConcurrentWriters.updateAndGet { prev -> maxOf(prev, active) }
                try {
                    attempts.incrementAndGet()
                    if (remainingAccessDenied.getAndDecrement() > 0) {
                        throw IOException(
                            "Unable to rename creds.pb.tmp",
                            AccessDeniedException("creds.pb"),
                        )
                    }
                    return backingStore.updateData(transform)
                } finally {
                    activeWriters.decrementAndGet()
                }
            }
        }

        val credentialStore = TinkCredentialStore.createForTesting(
            dataStore = flakyStore,
            ioDispatcher = Dispatchers.IO,
        )

        credentialStore.saveCredentials(CalDavCredentials("alice", "pw-1"))
        assertThat(attempts.get()).isEqualTo(3)
        assertThat(credentialStore.getCredentials()).isEqualTo(CalDavCredentials("alice", "pw-1"))

        val gate = CompletableDeferred<Unit>()
        withTimeout(10_000) {
            val jobs = List(8) { idx ->
                async(Dispatchers.IO) {
                    gate.await()
                    if (idx % 2 == 0) {
                        credentialStore.saveCredentials(CalDavCredentials("user-$idx", "pw-$idx"))
                    } else {
                        credentialStore.clearCredentials()
                    }
                }
            }
            gate.complete(Unit)
            jobs.awaitAll()
        }
        assertThat(maxConcurrentWriters.get()).isEqualTo(1)

        remainingAccessDenied.set(1)
        attempts.set(0)
        credentialStore.clearCredentials()
        assertThat(attempts.get()).isEqualTo(2)
        assertThat(credentialStore.getCredentials()).isNull()
        assertThat(credentialStore.observeCredentials().first()).isNull()
    }

    @Test
    fun recoveringCredentialSerializer_rethrowsIoExceptionInsteadOfMarkingCorruption() = runBlocking {
        val ioBoom = IOException("Transient read error")
        val failingDelegate = object : Serializer<StoredCredentialsPayload> {
            override val defaultValue = StoredCredentialsPayload()
            override suspend fun readFrom(input: InputStream): StoredCredentialsPayload {
                throw ioBoom
            }

            override suspend fun writeTo(t: StoredCredentialsPayload, output: OutputStream) {}
        }
        val serializer = org.aralozkaya.weardo.shared.data.repository.RecoveringCredentialSerializer(failingDelegate)
        val thrown = runCatching {
            serializer.readFrom(ByteArray(0).inputStream())
        }.exceptionOrNull()
        assertThat(thrown).isSameInstanceAs(ioBoom)
    }
}
