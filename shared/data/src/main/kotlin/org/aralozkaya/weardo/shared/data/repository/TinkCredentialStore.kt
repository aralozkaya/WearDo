package org.aralozkaya.weardo.shared.data.repository

import android.annotation.SuppressLint
import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.tink.AeadSerializer
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.aralozkaya.weardo.shared.data.repository.DataStoreRetryUtils.updateDataWithMoveRetry
import org.aralozkaya.weardo.shared.model.CalDavCredentials
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.KeyStore
import kotlinx.coroutines.CancellationException

@Serializable
internal data class StoredCredentialsPayload(
    val username: String = "",
    val password: String = "",
    val serverUrl: String? = null,
)

private object StoredCredentialsSerializer : Serializer<StoredCredentialsPayload> {
    private val json = Json { ignoreUnknownKeys = true }

    override val defaultValue: StoredCredentialsPayload = StoredCredentialsPayload()

    override suspend fun readFrom(input: InputStream): StoredCredentialsPayload {
        val text = input.readBytes().toString(StandardCharsets.UTF_8)
        if (text.isBlank()) return defaultValue
        return try {
            json.decodeFromString<StoredCredentialsPayload>(text)
        } catch (ex: Exception) {
            throw CorruptionException("Corrupted stored credentials payload", ex)
        }
    }

    override suspend fun writeTo(t: StoredCredentialsPayload, output: OutputStream) {
        output.write(json.encodeToString(t).toByteArray(StandardCharsets.UTF_8))
    }
}

internal class RecoveringCredentialSerializer(
    private val delegate: Serializer<StoredCredentialsPayload>,
) : Serializer<StoredCredentialsPayload> {
    override val defaultValue: StoredCredentialsPayload = delegate.defaultValue

    override suspend fun readFrom(input: InputStream): StoredCredentialsPayload {
        return try {
            delegate.readFrom(input)
        } catch (ce: CancellationException) {
            throw ce
        } catch (ce: CorruptionException) {
            throw ce
        } catch (io: IOException) {
            // Preserve transient I/O errors instead of turning them into corruption
            // and wiping valid encrypted credentials via ReplaceFileCorruptionHandler.
            throw io
        } catch (ex: GeneralSecurityException) {
            throw CorruptionException("Corrupted encrypted credentials payload", ex)
        } catch (ex: Exception) {
            throw CorruptionException("Unreadable encrypted credentials payload", ex)
        }
    }

    override suspend fun writeTo(t: StoredCredentialsPayload, output: OutputStream) {
        delegate.writeTo(t, output)
    }
}

/**
 * Hardware/AndroidKeyStore-backed credential store using `datastore-tink:1.3.0` (`AeadSerializer`).
 * On devices or test environments where AndroidKeyStore/Tink fails with [GeneralSecurityException],
 * callers can supply [InMemoryCredentialStore] for Robolectric/JVM tests.
 */
class TinkCredentialStore private constructor(
    private val dataStore: DataStore<StoredCredentialsPayload>,
    private val ioDispatcher: CoroutineDispatcher,
) : CredentialStore {

    private val writeMutex = Mutex()

    override suspend fun getCredentials(): CalDavCredentials? = withContext(ioDispatcher) {
        observeCredentials().first()
    }

    override suspend fun saveCredentials(credentials: CalDavCredentials) {
        withContext(ioDispatcher) {
            writeMutex.withLock {
                dataStore.updateDataWithMoveRetry {
                    StoredCredentialsPayload(
                        username = credentials.username,
                        password = credentials.password,
                        serverUrl = credentials.serverUrl,
                    )
                }
            }
        }
    }

    override suspend fun clearCredentials() {
        withContext(ioDispatcher) {
            writeMutex.withLock {
                dataStore.updateDataWithMoveRetry { StoredCredentialsPayload() }
            }
        }
    }

    override fun observeCredentials(): Flow<CalDavCredentials?> =
        dataStore.data
            .map { payload ->
                if (payload.username.isBlank() && payload.password.isBlank()) {
                    null
                } else {
                    CalDavCredentials(
                        username = payload.username,
                        password = payload.password,
                        serverUrl = payload.serverUrl,
                    )
                }
            }
            .distinctUntilChanged()
            .flowOn(ioDispatcher)

    companion object {
        private const val KEYSET_NAME = "weardo_credentials_keyset"
        private const val KEYSET_PREFS = "weardo_credentials_keyset_prefs"
        private const val MASTER_KEY_ALIAS = "weardo_credentials_master_key"
        private const val MASTER_KEY_URI = "android-keystore://$MASTER_KEY_ALIAS"
        private const val STORE_FILENAME = "weardo_credentials.pb"

        @SuppressLint("ApplySharedPref")
        fun create(
            context: Context,
            ioDispatcher: CoroutineDispatcher,
        ): TinkCredentialStore {
            AeadConfig.register()
            val appContext = context.applicationContext
            val storeFile = File(appContext.filesDir, "datastore/$STORE_FILENAME")

            fun buildAead(): Aead = AndroidKeysetManager.Builder()
                .withSharedPref(appContext, KEYSET_NAME, KEYSET_PREFS)
                .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
                .withMasterKeyUri(MASTER_KEY_URI)
                .build()
                .keysetHandle
                .getPrimitive(RegistryConfiguration.get(), Aead::class.java)

            val aead: Aead = try {
                buildAead()
            } catch (ex: Exception) {
                if (ex !is GeneralSecurityException &&
                    ex !is IOException &&
                    ex !is IllegalStateException &&
                    ex !is IllegalArgumentException
                ) {
                    throw ex
                }
                // Recover from invalidated/corrupted keystore or keyset prefs by resetting state & regenerating keyset.
                resetCorruptedKeysetState(appContext, storeFile)
                buildAead()
            }

            return createWithAead(aead = aead, storeFile = storeFile, ioDispatcher = ioDispatcher)
        }

        @SuppressLint("ApplySharedPref")
        private fun resetCorruptedKeysetState(appContext: Context, storeFile: File) {
            runCatching {
                appContext.getSharedPreferences(KEYSET_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
            }
            runCatching {
                appContext.deleteSharedPreferences(KEYSET_PREFS)
            }
            runCatching {
                storeFile.delete()
                storeFile.parentFile?.listFiles()?.forEach { file ->
                    if (file.name.startsWith(STORE_FILENAME)) {
                        file.delete()
                    }
                }
            }
            runCatching {
                val keyStore = KeyStore.getInstance("AndroidKeyStore")
                keyStore.load(null)
                if (keyStore.containsAlias(MASTER_KEY_ALIAS)) {
                    keyStore.deleteEntry(MASTER_KEY_ALIAS)
                }
            }
        }

        internal fun createWithAead(
            aead: Aead,
            storeFile: File,
            ioDispatcher: CoroutineDispatcher,
            scope: CoroutineScope = CoroutineScope(ioDispatcher + SupervisorJob()),
        ): TinkCredentialStore {
            val baseSerializer = AeadSerializer(
                aead = aead,
                wrappedSerializer = StoredCredentialsSerializer,
                associatedData = "weardo.credentials.v1".toByteArray(StandardCharsets.UTF_8),
            )
            val dataStore = DataStoreFactory.create(
                serializer = RecoveringCredentialSerializer(baseSerializer),
                corruptionHandler = ReplaceFileCorruptionHandler { StoredCredentialsPayload() },
                scope = scope,
                produceFile = { storeFile },
            )
            return TinkCredentialStore(dataStore, ioDispatcher)
        }

        internal fun createForTesting(
            dataStore: DataStore<StoredCredentialsPayload>,
            ioDispatcher: CoroutineDispatcher,
        ): TinkCredentialStore = TinkCredentialStore(dataStore, ioDispatcher)
    }
}
