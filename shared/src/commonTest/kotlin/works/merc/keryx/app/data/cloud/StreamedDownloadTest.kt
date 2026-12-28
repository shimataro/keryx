package works.merc.keryx.app.data.cloud

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.writer
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import works.merc.keryx.app.core.CLOUD_DB_GZ_PATH
import works.merc.keryx.app.core.IO_CHUNK_BYTES
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.data.cloud.nextcloud.NextcloudStorage
import works.merc.keryx.app.data.cloud.AppPasswordCredentials
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.tempFileWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Every provider writes a download to disk while it arrives, so neither memory nor the size limit depends on its size. */
class StreamedDownloadTest {

    /**
     * Serves the body part by part, and ends it only once some of it is in the destination file: a client that reads the
     * whole body first never gets there. It goes on sending meanwhile, since Ktor's `readRemaining` can take in all that has
     * arrived and hand it over only when more does.
     */
    private fun assertStreams(vararg before: String, headers: Pair<String, String>, storage: (HttpClient) -> CloudStorage) = runTest {
        val dest = tempFileWith(ByteArray(0), "keryx-streamed-")
        withContext(Dispatchers.Default) {
            coroutineScope {
                val bodies = CoroutineScope(coroutineContext)
                var calls = 0
                var written = false
                var sent = 0
                val client = HttpClient(
                    MockEngine {
                        val call = calls++
                        if (call < before.size) return@MockEngine respond(before[call], HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                        assertEquals("identity", it.headers[HttpHeaders.AcceptEncoding], "the stored bytes are asked for")
                        val body = bodies.writer {
                            withTimeoutOrNull(10.seconds) {
                                while (!written) {
                                    channel.writeFully(ByteArray(PART))
                                    sent += PART
                                    channel.flush()
                                    delay(10)
                                    written = (SystemFileSystem.metadataOrNull(Path(dest))?.size ?: 0) > 0
                                }
                            }
                        }.channel
                        respond(body, HttpStatusCode.OK, headersOf(headers.first, headers.second))
                    },
                ) { expectSuccess = false }

                assertIs<Result.Ok<CloudFileMeta>>(storage(client).download(CLOUD_DB_GZ_PATH, dest))
                assertTrue(written, "a part reaches the file before the body ends")
                assertEquals(sent, FileIO.readBytes(dest)?.size)
            }
        }
    }

    @Test
    fun dropboxStreamsADownload() =
        assertStreams(headers = "dropbox-api-result" to """{"rev":"r1"}""") { DropboxStorage(it, accessTokenProvider = { Result.Ok("tok") }) }

    @Test
    fun googleDriveStreamsADownload() =
        assertStreams("""{"files":[{"id":"F1","version":"1"}]}""", headers = "x-none" to "1") { GoogleDriveStorage(it, accessTokenProvider = { Result.Ok("tok") }) }

    @Test
    fun oneDriveStreamsADownload() =
        assertStreams("""{"eTag":"e1","@microsoft.graph.downloadUrl":"https://dl.example/blob"}""", headers = "x-none" to "1") {
            OneDriveStorage(it, accessTokenProvider = { Result.Ok("tok") })
        }

    @Test
    fun nextcloudStreamsADownload() =
        assertStreams(headers = HttpHeaders.ETag to "\"e1\"") { NextcloudStorage(it, credentialsProvider = { Result.Ok(CREDENTIALS) }) }

    private companion object {
        const val PART = 4 * IO_CHUNK_BYTES
        val CREDENTIALS = AppPasswordCredentials("https://cloud.example.com/nc", "alice", "alice", "app-pass")
    }
}
