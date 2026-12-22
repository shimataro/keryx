package works.merc.keryx.app.data.cloud

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.statement.bodyAsBytes
import kotlinx.coroutines.runBlocking
import works.merc.keryx.app.tempFileWith
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [fileDownloadTimeout] and [uploadFile] against a real socket and the desktop's real engine, with short times standing
 * in for the minute and the hour: a client whose ordinary request timeout is [ORDINARY_MS] moves [CHUNKS] chunks, the
 * server taking or giving one every [CHUNK_EVERY_MS], which takes several times as long. The file is far larger than the
 * loopback socket's buffers, so the server's pace is the client's.
 */
class CloudTransferTimeoutTest {
    private enum class Peer { MOVES, STALLS_AFTER_ONE_CHUNK, NEVER_ANSWERS }

    @Volatile
    private var peer = Peer.MOVES

    @Volatile
    private var received = 0
    private val threads = Executors.newCachedThreadPool()

    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        executor = threads
        createContext("/") { exchange ->
            try {
                val upload = exchange.requestMethod == "PUT"
                if (!upload) exchange.sendResponseHeaders(200, (CHUNKS * CHUNK_BYTES).toLong())
                received = 0
                repeat(CHUNKS) { i ->
                    if (upload) {
                        received += exchange.requestBody.readNBytes(CHUNK_BYTES).size
                    } else {
                        exchange.responseBody.write(ByteArray(CHUNK_BYTES))
                        exchange.responseBody.flush()
                    }
                    when {
                        peer == Peer.MOVES -> Thread.sleep(CHUNK_EVERY_MS)
                        peer == Peer.STALLS_AFTER_ONE_CHUNK && i == 0 -> Thread.sleep(STUCK_MS)
                    }
                }
                if (peer == Peer.NEVER_ANSWERS) Thread.sleep(STUCK_MS)
                if (upload) exchange.sendResponseHeaders(200, -1)
                exchange.close()
            } catch (_: IOException) {
                // The client gave up, as some of these tests want it to.
            } catch (_: InterruptedException) {
                // The test is over.
            }
        }
        start()
    }
    private val url = "http://127.0.0.1:${server.address.port}/ks.db.gz"
    private val source = tempFileWith(ByteArray(CHUNKS * CHUNK_BYTES), "keryx-slow-upload-")

    private val client = HttpClient(CIO) {
        install(HttpTimeout) {
            connectTimeoutMillis = 5_000
            requestTimeoutMillis = ORDINARY_MS
        }
    }

    @AfterTest
    fun tearDown() {
        client.close()
        threads.shutdownNow()
        server.stop(0)
        File(source).delete()
    }

    private suspend fun download(totalMs: Long = LONG_MS): Int =
        client.get(url) { fileDownloadTimeout("/ks.db.gz", totalMs, STALL_MS) }.bodyAsBytes().size

    private suspend fun upload(totalMs: Long = LONG_MS) {
        uploadFile("/ks.db.gz", FileUploadContent(source), totalMs, STALL_MS) { body -> client.put(url) { body() } }
    }

    /** Fails with a timeout, and sooner than the peer would have gone on. */
    private suspend fun assertTimesOut(transfer: suspend () -> Unit) {
        val start = System.nanoTime()
        assertFailsWith<IOException> { transfer() }
        assertTrue((System.nanoTime() - start) / 1_000_000 < STUCK_MS, "gave up early")
    }

    @Test
    fun aDownloadThatKeepsMovingOutlastsTheOrdinaryTimeout() = runBlocking {
        assertFailsWith<IOException>("the ordinary timeout would cut it off") { client.get(url).bodyAsBytes() }
        assertEquals(CHUNKS * CHUNK_BYTES, download())
    }

    @Test
    fun anUploadThatKeepsMovingOutlastsTheOrdinaryTimeoutAndTheStallLimit() = runBlocking {
        upload()
        assertEquals(CHUNKS * CHUNK_BYTES, received)
    }

    @Test
    fun aTransferThatStopsMovingIsGivenUp() = runBlocking {
        peer = Peer.STALLS_AFTER_ONE_CHUNK
        assertTimesOut { download() }
        assertTimesOut { upload() }
    }

    @Test
    fun anUploadThatGetsNoAnswerIsGivenUp() = runBlocking {
        peer = Peer.NEVER_ANSWERS
        assertTimesOut { upload() }
    }

    @Test
    fun aTransferThatKeepsMovingIsGivenUpAtTheOverallLimit() = runBlocking {
        assertTimesOut { download(totalMs = ORDINARY_MS) }
        assertTimesOut { upload(totalMs = ORDINARY_MS) }
    }

    private companion object {
        const val ORDINARY_MS = 500L
        const val CHUNKS = 12
        const val CHUNK_BYTES = 2 * 1024 * 1024
        const val CHUNK_EVERY_MS = 250L

        /** Several times [CHUNK_EVERY_MS], so a slow machine does not make a moving transfer look stuck. */
        const val STALL_MS = 1_500L
        const val LONG_MS = 30_000L
        const val STUCK_MS = 8_000L
    }
}
