package works.merc.keryx.app.data.cloud

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.CLOUD_TRANSFER_STALL_TIMEOUT_MS
import works.merc.keryx.app.core.CLOUD_TRANSFER_TIMEOUT_MS
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.data.cloud.nextcloud.NextcloudStorage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Every provider gives the requests that carry a sync data file's contents — and no other request — the long transfer
 * timeouts ([fileDownloadTimeout], [uploadFile]); the pointer's contents keep the ordinary one.
 */
class FileTransferTimeoutTest {
    private class Provider(val name: String, val isTransfer: (HttpRequestData) -> Boolean, val storage: (HttpClient) -> CloudStorage)

    private val token: suspend () -> Result<String?> = { Result.Ok("tok") }

    private val providers = listOf(
        Provider("Dropbox", { it.url.encodedPath.endsWith("/files/download") || it.url.encodedPath.endsWith("/files/upload") }) {
            DropboxStorage(it, accessTokenProvider = token)
        },
        Provider("OneDrive", { it.url.host == "dl.example" || it.method == HttpMethod.Put }) { OneDriveStorage(it, accessTokenProvider = token) },
        Provider("Google Drive", { it.url.encodedPath.startsWith("/upload/") || it.url.parameters["alt"] == "media" }) {
            GoogleDriveStorage(it, accessTokenProvider = token)
        },
        Provider("Nextcloud", { it.method == HttpMethod.Put || it.method == HttpMethod.Get }) {
            NextcloudStorage(
                it,
                credentialsProvider = { Result.Ok(AppPasswordCredentials("https://cloud.example", "user", "login", "password")) },
                newTempName = { ".upload-1.tmp" },
            )
        },
    )

    /** Answers any request of any of the providers with a success that lets the operation go on. */
    private fun client(provider: String, history: MutableList<HttpRequestData>) = HttpClient(
        MockEngine { request ->
            history += request
            val json = when (provider) {
                "Dropbox" -> """{"rev":"r1"}"""
                "OneDrive" -> """{"eTag":"r1","@microsoft.graph.downloadUrl":"https://dl.example/blob"}"""
                else -> if (request.url.encodedPath.endsWith("/files") && request.method == HttpMethod.Get) {
                    """{"files":[{"id":"i1","version":"1","name":"x"}]}"""
                } else {
                    """{"id":"i1","version":"1"}"""
                }
            }
            if (provider == "OneDrive" && request.url.host == "dl.example" && request.url.encodedPath == "/blob") {
                respond("", HttpStatusCode.Found, headersOf("Location", "https://dl.example/blob2"))
            } else {
                respond(json, HttpStatusCode.OK, headersOf("ETag" to listOf("\"r1\""), "dropbox-api-result" to listOf("""{"rev":"r1"}""")))
            }
        },
    ) {
        expectSuccess = false
        followRedirects = false
    }

    @Test
    fun onlyTheRequestsCarryingADataFileGetTheTransferTimeout() = runTest {
        for (provider in providers) {
            for (path in listOf("/ks-g-d-1.db.gz", SYNC_POINTER_PATH)) {
                val history = mutableListOf<HttpRequestData>()
                val storage = provider.storage(client(provider.name, history))
                val source = uploadSourceOf(byteArrayOf(1))
                val where = "${provider.name} $path"

                assertIs<Result.Ok<*>>(storage.download(path, downloadDestPath()), "$where download")
                assertTrue(history.any(provider.isTransfer), "$where download")
                val downloads = history.size
                assertIs<Result.Ok<*>>(storage.upload(path, source, null), "$where upload")
                assertTrue(history.drop(downloads).any(provider.isTransfer), "$where upload")
                val uploads = history.size
                // Drive answers the create's name lookup with a file, so only its request matters, not its result.
                storage.create(path, source, null)
                storage.downloadListed(CloudFileEntry(path.removePrefix("/"), "i1:1", 1), downloadDestPath())
                storage.metadata(path)
                storage.delete(path)
                assertTrue(history.size > uploads)

                for (request in history) {
                    val timeouts = request.getCapabilityOrNull(HttpTimeoutCapability)
                    val what = "$where: ${request.method.value} ${request.url}"
                    if (path != SYNC_POINTER_PATH && provider.isTransfer(request)) {
                        assertEquals(CLOUD_TRANSFER_TIMEOUT_MS, timeouts?.requestTimeoutMillis, what)
                        // An upload's stall is watched by uploadFile, not by the engine.
                        val idle = if (request.body is FileUploadContent) CLOUD_TRANSFER_TIMEOUT_MS else CLOUD_TRANSFER_STALL_TIMEOUT_MS
                        assertEquals(idle, timeouts?.socketTimeoutMillis, what)
                    } else {
                        assertNull(timeouts?.requestTimeoutMillis, what)
                    }
                }
            }
        }
    }
}
