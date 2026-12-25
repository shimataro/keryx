package works.merc.keryx.app.data.cloud

import kotlinx.io.IOException
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.ByteReadChannel
import io.ktor.http.headersOf
import io.ktor.http.HttpHeaders
import io.ktor.client.request.prepareGet
import works.merc.keryx.app.core.CloudDownloadNotSavedException
import works.merc.keryx.app.core.CloudDownloadTooLargeException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.close
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.io.Buffer
import kotlinx.io.RawSink
import kotlinx.io.readByteArray
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.tempFileWith
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The file/HTTP streaming helpers the cloud providers share. The sync DB is the largest payload
 * this app moves, so these exist specifically so it never becomes a `ByteArray`.
 */
class CloudFileTransferTest {

    private fun tempFile(bytes: ByteArray): String = tempFileWith(bytes, "keryx-transfer-")

    /** Bigger than the helpers' internal chunk, so the multi-chunk loop is actually exercised. */
    private fun multiChunkBytes(): ByteArray = Random(7).nextBytes(200 * 1024)

    @Test
    fun bodyIsWrittenToTheDestinationFileVerbatim() = runTest {
        val payload = multiChunkBytes()
        val client = HttpClient(MockEngine { respond(payload, HttpStatusCode.OK) }) { expectSuccess = false }
        val dest = tempFileWith(ByteArray(0), "keryx-dest-")

        client.get("https://example.invalid/x").writeBodyToFile(dest, payload.size.toLong())

        assertContentEquals(payload, FileIO.readBytes(dest))
    }

    @Test
    fun writingToAnExistingFileReplacesItRatherThanAppending() = runTest {
        // The download destination is a reused temp path, so a shorter payload must not leave the
        // tail of a previous, larger one behind — that would be a corrupt DB handed to the merge.
        val dest = tempFile(ByteArray(100 * 1024) { 0xFF.toByte() })
        val payload = byteArrayOf(1, 2, 3, 4)
        val client = HttpClient(MockEngine { respond(payload, HttpStatusCode.OK) }) { expectSuccess = false }

        client.get("https://example.invalid/x").writeBodyToFile(dest, payload.size.toLong())

        assertContentEquals(payload, FileIO.readBytes(dest))
    }

    @Test
    fun bodyExceedingTheSizeLimitThrows() = runTest {
        // A hostile or corrupt cloud file could be arbitrarily large; the limit exists so it
        // can't exhaust disk before any content validation ever inspects it.
        val payload = multiChunkBytes()
        val client = HttpClient(MockEngine { respond(payload, HttpStatusCode.OK) }) { expectSuccess = false }
        val dest = tempFileWith(ByteArray(0), "keryx-dest-")

        assertFailsWith<CloudDownloadTooLargeException> {
            client.get("https://example.invalid/x").writeBodyToFile(dest, (payload.size - 1).toLong())
        }
    }

    /** A full disk fails the write, or the flush at the end; neither is the connection's failure. */
    @Test
    fun aDownloadThatCannotBeWrittenIsToldApartFromAFailedConnection() = runTest {
        val payload = multiChunkBytes()
        val client = HttpClient(MockEngine { respond(payload, HttpStatusCode.OK) }) { expectSuccess = false }
        val full = object : RawSink {
            var room = 0L
            override fun write(source: Buffer, byteCount: Long) {
                if (byteCount > room) throw IOException("No space left on device")
                room -= byteCount
                source.skip(byteCount)
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        for (room in listOf(0L, payload.size - 1L)) {
            full.room = room
            assertFailsWith<CloudDownloadNotSavedException>("room for $room") {
                client.get("https://example.invalid/x").writeBodyToFile("unused", payload.size.toLong()) { full }
            }
        }
    }

    /** Fewer bytes than the response declared: a connection that closes early may end the body without an error. */
    @Test
    fun aBodyShorterThanDeclaredIsAnError() = runTest {
        val dest = tempFileWith(ByteArray(0), "keryx-dest-")
        val length = HttpHeaders.ContentLength to listOf("200")
        for (headers in listOf(headersOf(length)) + listOf("identity", "gzip").map { headersOf(length, HttpHeaders.ContentEncoding to listOf(it)) }) {
            val client = HttpClient(MockEngine { respond(ByteReadChannel(ByteArray(100)), HttpStatusCode.OK, headers) }) { expectSuccess = false }

            assertFailsWith<IOException>("$headers") {
                client.prepareGet("https://example.invalid/x").execute { it.writeBodyToFile(dest, 1_000) }
            }
        }
    }

    /** An engine may decode an encoded body, which then has more bytes than were declared. */
    @Test
    fun anEncodedBodyMayBeLongerThanDeclared() = runTest {
        val dest = tempFileWith(ByteArray(0), "keryx-dest-")
        val headers = headersOf(HttpHeaders.ContentLength to listOf("20"), HttpHeaders.ContentEncoding to listOf("gzip"))
        val client = HttpClient(MockEngine { respond(ByteReadChannel(ByteArray(100)), HttpStatusCode.OK, headers) }) { expectSuccess = false }

        client.prepareGet("https://example.invalid/x").execute { it.writeBodyToFile(dest, 1_000) }

        assertEquals(100, FileIO.readBytes(dest)?.size)
    }

    /** The connection fails while nothing is being read (a chunk is being written to disk, say). */
    @Test
    fun aConnectionThatFailsBetweenTwoReadsIsAnError() = runTest {
        val dest = tempFileWith(ByteArray(0), "keryx-dest-")
        val body = ByteChannel()
        val client = HttpClient(MockEngine { respond(body, HttpStatusCode.OK) }) { expectSuccess = false }

        assertFailsWith<IOException> {
            client.prepareGet("https://example.invalid/x").execute { response ->
                body.writeFully(ByteArray(10))
                body.flush()
                body.close(IOException("connection reset"))
                response.writeBodyToFile(dest, 1_000)
            }
        }
    }

    @Test
    fun uploadContentStreamsTheFileAndReportsItsLength() = runTest {
        val payload = multiChunkBytes()
        val source = tempFile(payload)
        var sent: ByteArray? = null
        val client = HttpClient(
            MockEngine { request ->
                sent = (request.body as OutgoingContent.WriteChannelContent).collect()
                respond("", HttpStatusCode.OK)
            }
        ) { expectSuccess = false }

        val content = FileUploadContent(source)
        assertEquals(payload.size.toLong(), content.contentLength)
        client.post("https://example.invalid/x") { setBody(content) }

        assertContentEquals(payload, sent)
    }

    @Test
    fun uploadContentWrapsTheFileInItsPrefixAndSuffix() = runTest {
        // Google Drive's multipart/related upload needs a JSON metadata part before the file and a
        // boundary terminator after it, without the envelope forcing the file into memory.
        val payload = multiChunkBytes()
        val source = tempFile(payload)
        val prefix = "PREFIX".encodeToByteArray()
        val suffix = "SUFFIX".encodeToByteArray()
        var sent: ByteArray? = null
        val client = HttpClient(
            MockEngine { request ->
                sent = (request.body as OutgoingContent.WriteChannelContent).collect()
                respond("", HttpStatusCode.OK)
            }
        ) { expectSuccess = false }

        val content = FileUploadContent(source, prefix = prefix, suffix = suffix)
        assertEquals((prefix.size + payload.size + suffix.size).toLong(), content.contentLength)
        client.post("https://example.invalid/x") { setBody(content) }

        assertContentEquals(prefix + payload + suffix, sent)
    }

    /** Drains a [OutgoingContent.WriteChannelContent] into the bytes it would put on the wire. */
    private suspend fun OutgoingContent.WriteChannelContent.collect(): ByteArray {
        val channel = ByteChannel(autoFlush = true)
        val collected = mutableListOf<Byte>()
        kotlinx.coroutines.coroutineScope {
            launch {
                writeTo(channel)
                channel.close()
            }
            while (true) {
                val packet = channel.readRemaining(8 * 1024L)
                if (packet.exhausted()) break
                collected += packet.readByteArray().toList()
            }
        }
        return collected.toByteArray()
    }
}
