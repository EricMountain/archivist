package fr.enry.archivist.data.repo

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import fr.enry.archivist.crypto.MasterKey
import fr.enry.archivist.crypto.NoteCodec
import fr.enry.archivist.data.local.InstanceStore
import fr.enry.archivist.data.local.TokenStore
import fr.enry.archivist.data.local.db.AppDatabase
import fr.enry.archivist.data.local.db.buildTestDatabase
import fr.enry.archivist.data.remote.ArchivistApiFactory
import fr.enry.archivist.data.remote.CognitoAuthClient
import fr.enry.archivist.data.remote.DiscoveryDocument
import fr.enry.archivist.testutil.FakeCognitoAuthApi
import fr.enry.archivist.testutil.FakeSharedPreferences
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Notes plan step 4: the ciphertext cache's sync, the in-memory index (N2) and saving. */
class NoteRepositoryTest {
    private lateinit var server: MockWebServer
    private lateinit var tempDir: File
    private lateinit var db: AppDatabase
    private lateinit var instanceStore: InstanceStore
    private lateinit var holder: MasterKeyHolder
    private lateinit var scope: CoroutineScope
    private lateinit var repository: NoteRepository

    private val json = Json { ignoreUnknownKeys = true }
    private val rawKey = ByteArray(32) { it.toByte() }
    private val dek = ByteArray(32) { (it + 1).toByte() }
    private val encDek = b64(MasterKey.of(rawKey).wrapDek(dek))

    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        tempDir = Files.createTempDirectory("note-repository-test").toFile()
        instanceStore = InstanceStore(PreferenceDataStoreFactory.create(produceFile = { File(tempDir, "i.preferences_pb") }), json)
        db = buildTestDatabase()
        holder = MasterKeyHolder()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val factory =
            ArchivistApiFactory(
                baseOkHttpClient = OkHttpClient.Builder().build(),
                json = json,
                tokenStore = TokenStore(FakeSharedPreferences(), json),
                cognitoAuthClient = CognitoAuthClient(FakeCognitoAuthApi(), json),
            )
        repository = NoteRepository(db, instanceStore, factory, holder, scope, Dispatchers.IO)
        runBlocking {
            instanceStore.save(
                "photos.example.com",
                DiscoveryDocument(
                    apiBase = server.url("/api").toString().trimEnd('/'),
                    region = "eu-west-1",
                    cognito = DiscoveryDocument.CognitoConfig(userPoolId = "eu-west-1_XXXXXXXXX", clientId = "client-id"),
                    cryptoVersion = 1,
                    instanceName = "Home photos",
                ),
            )
        }
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        server.shutdown()
        tempDir.deleteRecursively()
        db.close()
    }

    private fun unlock() = holder.set(MasterKey.of(rawKey.copyOf()))

    private fun row(
        id: String,
        day: Int,
        text: String,
    ): String {
        val sealed = NoteCodec.encrypt(dek, id, text)
        return """{"photoId":"$id","takenAt":"2026-07-%02dT10:00:00.000Z","tzOffsetMin":0,"enc":"${b64(sealed.ciphertext)}",""".format(day) +
            """"iv":"${b64(sealed.iv)}","encDek":"$encDek","encKeyId":"mk-1"}"""
    }

    private fun page(
        rows: List<String>,
        version: Int,
        next: String? = null,
    ) = """{"notes":[${rows.joinToString(",")}],"total":${rows.size},"version":$version${next?.let { ",\"next\":\"$it\"" } ?: ""}}"""

    private suspend fun awaitIndex(predicate: (NoteIndex) -> Boolean): NoteIndex = withTimeout(5_000) { repository.index.first(predicate) }

    private val a1 = "01J00000000000000000000001"
    private val a4 = "01J00000000000000000000004"

    @Test
    fun `sync walks every page, caches the etag, then honours a 304`() =
        runBlocking {
            server.enqueue(MockResponse().setHeader("etag", "\"nt-5\"").setBody(page(listOf(row(a1, 14, "Fushimi Inari at dawn")), 5, next = "c1")))
            server.enqueue(MockResponse().setBody(page(listOf(row(a4, 2, "Cousins' wedding, église Saint-Étienne")), 5)))
            repository.sync()
            assertNull(server.takeRequest().getHeader("If-None-Match"))
            assertTrue(server.takeRequest().path!!.contains("cursor=c1"))
            assertEquals(2, db.noteDao().rows().size)

            server.enqueue(MockResponse().setResponseCode(304))
            repository.sync()
            assertEquals("\"nt-5\"", server.takeRequest().getHeader("If-None-Match"))
            assertEquals(2, db.noteDao().rows().size)
        }

    @Test
    fun `a version that moves between pages restarts the walk`() =
        runBlocking {
            server.enqueue(MockResponse().setHeader("etag", "\"nt-5\"").setBody(page(listOf(row(a1, 14, "old")), 5, next = "c1")))
            server.enqueue(MockResponse().setBody(page(emptyList(), 6)))
            server.enqueue(MockResponse().setHeader("etag", "\"nt-6\"").setBody(page(listOf(row(a4, 2, "new")), 6)))
            repository.sync()
            assertEquals(3, server.requestCount)
            assertEquals(listOf(a4), db.noteDao().rows().map { it.photoId })
            assertEquals("\"nt-6\"", db.noteDao().etag())
        }

    @Test
    fun `the index is empty while locked, decrypted and folded once unlocked, and emptied on lock`() =
        runBlocking {
            server.enqueue(MockResponse().setBody(page(listOf(row(a1, 14, "Fushimi Inari at dawn"), row(a4, 2, "Église Saint-Étienne")), 2)))
            repository.sync()
            assertFalse(repository.index.value.unlocked)
            assertEquals(emptyList<Any>(), repository.matches("inari"))

            unlock()
            val index = awaitIndex { it.unlocked && it.entries.size == 2 }
            assertEquals("fushimi inari at dawn", index.entries.single { it.photoId == a1 }.folded)
            assertEquals(listOf(a4), repository.matches("ETIENNE").map { it.photoId })

            holder.clear()
            awaitIndex { !it.unlocked }
            assertEquals(emptyList<Any>(), repository.matches("etienne"))
        }

    private fun target(rev: Int) = NoteTarget(a1, encDek, "mk-1", "2026-07-14T10:00:00.000Z", 0, rev)

    @Test
    fun `save encrypts, sends ifRev, patches its own row and drops the etag`() =
        runBlocking {
            db.noteDao().setEtag("\"nt-1\"")
            unlock()
            server.enqueue(MockResponse().setBody("""{"noteRev":1}"""))
            val outcome = repository.save(target(0), "  Harbour at dusk  ")
            assertEquals(NoteSaveOutcome.Saved(1, "Harbour at dusk"), outcome)

            val sent = json.parseToJsonElement(server.takeRequest().also { assertEquals("PUT", it.method) }.body.readUtf8()).toString()
            assertTrue(sent.contains("\"ifRev\":0"))
            assertFalse(sent.contains("Harbour"))
            assertNull(db.noteDao().etag())
            awaitIndex { it.entries.isNotEmpty() }
            assertEquals(listOf(a1), repository.matches("harb").map { it.photoId })

            // Blank clears: note null, row gone.
            server.enqueue(MockResponse().setBody("""{"noteRev":2}"""))
            assertEquals(NoteSaveOutcome.Saved(2, null), repository.save(target(1), "   "))
            assertTrue(server.takeRequest().body.readUtf8().contains("\"note\":null"))
            assertEquals(emptyList<Any>(), db.noteDao().rows())
        }

    @Test
    fun `a 409 is a conflict and changes nothing locally`() =
        runBlocking {
            unlock()
            server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":{"code":"CONFLICT","message":"note changed"}}"""))
            assertEquals(NoteSaveOutcome.Conflict, repository.save(target(0), "mine"))
            assertEquals(emptyList<Any>(), db.noteDao().rows())
        }

    @Test
    fun `saving while locked fails without a request`() =
        runBlocking {
            assertTrue(repository.save(target(0), "x") is NoteSaveOutcome.Error)
            assertEquals(0, server.requestCount)
        }
}
