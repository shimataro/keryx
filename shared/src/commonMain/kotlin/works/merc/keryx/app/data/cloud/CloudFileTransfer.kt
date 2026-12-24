package works.merc.keryx.app.data.cloud

import io.ktor.client.request.header
import io.ktor.http.contentLength
import io.ktor.http.HttpHeaders
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readRemaining
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlinx.io.RawSink
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import works.merc.keryx.app.core.CloudDownloadNotSavedException
import works.merc.keryx.app.core.CloudDownloadTooLargeException
import works.merc.keryx.app.core.CLOUD_TRANSFER_STALL_TIMEOUT_MS
import works.merc.keryx.app.core.CLOUD_TRANSFER_TIMEOUT_MS
import works.merc.keryx.app.core.CLOUD_UPLOAD_STALL_TIMEOUT_MS
import works.merc.keryx.app.core.IO_CHUNK_BYTES

/**
 * Sets up a request that receives the contents of [path]: with the time [fileDownloadTimeout] gives, and asking for the
 * bytes as they are stored, so that [writeBodyToFile] can check their number.
 */
internal fun HttpRequestBuilder.fileDownload(path: String) {
    header(HttpHeaders.AcceptEncoding, "identity")
    fileDownloadTimeout(path)
}

/**
 * Gives a request that receives the contents of [path] the time a sync data file may take: [CLOUD_TRANSFER_TIMEOUT_MS]
 * in all, and [CLOUD_TRANSFER_STALL_TIMEOUT_MS] without any data. Every other request keeps the client's ordinary
 * timeouts, and so do the contents of the pointer and of the markers (`.json`): they are tiny, and a pointer write must be
 * over soon ([works.merc.keryx.app.core.KS_ORPHAN_SETTLE_MS]).
 *
 * @param totalMs Replaced by tests only, as [stallMs].
 */
internal fun HttpRequestBuilder.fileDownloadTimeout(
    path: String,
    totalMs: Long = CLOUD_TRANSFER_TIMEOUT_MS,
    stallMs: Long = CLOUD_TRANSFER_STALL_TIMEOUT_MS,
) {
    if (!isDataFile(path)) return
    timeout {
        requestTimeoutMillis = totalMs
        socketTimeoutMillis = stallMs
    }
}

/**
 * Runs [request], which sends [content] as the contents of [path], with the time [fileDownloadTimeout] gives, but
 * [CLOUD_UPLOAD_STALL_TIMEOUT_MS] without progress. The lambda it is given sets the body and the timeouts on the request.
 *
 * The stall is watched here, by what [content] could hand to the connection, rather than by the engine's socket timeout:
 * CIO counts a socket it has *read* nothing from as idle, so an upload that keeps moving, during which the server has
 * nothing to say, would be cut off by it. What the connection took may still sit in buffers on its way out, which is why the
 * limit is the longer one. The wait for the response after the last byte counts as a stall too.
 *
 * @throws IOException When nothing moved for [stallMs].
 */
internal suspend fun <T> uploadFile(
    path: String,
    content: FileUploadContent,
    totalMs: Long = CLOUD_TRANSFER_TIMEOUT_MS,
    stallMs: Long = CLOUD_UPLOAD_STALL_TIMEOUT_MS,
    request: suspend (body: HttpRequestBuilder.() -> Unit) -> T,
): T {
    if (!isDataFile(path)) return request { setBody(content) }
    return coroutineScope {
        val sending = async {
            request {
                timeout {
                    requestTimeoutMillis = totalMs
                    // Not left unset: OkHttp's own default (10 s) would cut off a server slow to answer a large upload.
                    socketTimeoutMillis = totalMs
                }
                setBody(content)
            }
        }
        var stalled = false
        // By the real clock, whatever the caller's dispatcher: it times a real connection.
        val watcher = launch(Dispatchers.Default) {
            while (withTimeoutOrNull(stallMs) { content.moved.receive() } != null) Unit
            stalled = true
            sending.cancel()
        }
        try {
            sending.await()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (!stalled) throw e
            throw IOException("Upload stalled: nothing moved for $stallMs ms")
        } finally {
            watcher.cancel()
        }
    }
}

/** Whether [path] names a file of sync data (a delta, a base, a pre-delta database) rather than a pointer or marker. */
private fun isDataFile(path: String): Boolean = !path.endsWith(".json")

/**
 * Streams this response's body into the file at [destPath], replacing any existing file.
 *
 * The sync DB is the largest thing this app moves — tens of megabytes on a mature subscription
 * list — and it always ends up on disk anyway (the merge attaches it as a file). Reading it into
 * a `ByteArray` first would put that whole payload on the heap for no benefit, so it is copied
 * through in [IO_CHUNK_BYTES] pieces instead. That holds only for a response still being received, inside
 * `prepareGet(…).execute { … }`: Ktor reads a plain `get`'s whole body into memory before returning it.
 *
 * @param destPath Filesystem path to write the body to.
 * @param maxBytes Upper bound on the written size. Throws [CloudDownloadTooLargeException] before writing a chunk that would
 * cross it — a defense against an oversized (or incompressible-archive) cloud file exhausting
 * disk before any content validation runs.
 * @param open Opens the file; replaced by tests only.
 * @throws IOException When the body ended early: the connection failed, or fewer bytes came than the response declared.
 * Neither ends the loop below with an error of its own, and a file cut short must never be taken for the cloud's.
 * @throws CloudDownloadNotSavedException When the file could not be written.
 */
internal suspend fun HttpResponse.writeBodyToFile(
    destPath: String,
    maxBytes: Long,
    open: (String) -> RawSink = { SystemFileSystem.sink(Path(it)) },
) {
    val channel = bodyAsChannel()
    var total = 0L
    val sink = savingLocally { open(destPath).buffered() }
    try {
        while (true) {
            val packet = channel.readRemaining(IO_CHUNK_BYTES.toLong())
            if (packet.exhausted()) break
            val bytes = packet.readByteArray()
            total += bytes.size
            if (total > maxBytes) {
                throw CloudDownloadTooLargeException("Downloaded body exceeds the $maxBytes-byte limit")
            }
            savingLocally { sink.write(bytes) }
        }
        // Writes out what is still buffered, so it can fail as any write can.
        savingLocally { sink.close() }
    } catch (e: Throwable) {
        runCatching { sink.close() }
        throw e
    }
    // A channel closed by a failure between two reads just reads as ended.
    channel.closedCause?.let { cause ->
        currentCoroutineContext().ensureActive()
        throw IOException("Download interrupted after $total bytes", cause)
    }
    // A server that encodes the body although asked not to ([fileDownload]) declares the encoded length. Some engines decode
    // it (Darwin's then drops the declared length), others hand it over as it came; more bytes than declared are let pass.
    val encoding = headers[HttpHeaders.ContentEncoding]?.trim().orEmpty()
    val encoded = encoding.isNotEmpty() && !encoding.equals("identity", ignoreCase = true)
    val declared = contentLength()
    if (declared != null && (total < declared || (total > declared && !encoded))) throw IOException("Download ended after $total of $declared bytes")
}

/** Runs [action], which touches the destination file alone, telling its failure apart from the connection's: both are [IOException]s. */
private inline fun <T> savingLocally(action: () -> T): T = try {
    action()
} catch (e: IOException) {
    throw CloudDownloadNotSavedException("The download could not be saved: ${e.message}")
}

/**
 * A request body that streams the file at [sourcePath] instead of holding it in memory.
 *
 * [prefix] and [suffix] are written verbatim around the file's contents, which is what lets Google
 * Drive's `multipart/related` upload (a JSON metadata part, then the file, then the boundary
 * terminator) stream as well — assembling that envelope with `prefix + bytes + suffix` would put
 * two full copies of the database on the heap.
 *
 * `contentLength` is reported from the file's own metadata plus the envelope: the providers'
 * upload endpoints are happier with a known length than with chunked transfer, and it costs one
 * stat call.
 */
internal class FileUploadContent(
    private val sourcePath: String,
    override val contentType: ContentType = ContentType.Application.OctetStream,
    private val prefix: ByteArray = ByteArray(0),
    private val suffix: ByteArray = ByteArray(0),
) : OutgoingContent.WriteChannelContent() {

    override val contentLength: Long? =
        SystemFileSystem.metadataOrNull(Path(sourcePath))?.size
            ?.let { it + prefix.size + suffix.size }

    /** Signalled whenever the connection took some of the body, into its buffers at least; see [uploadFile]. */
    val moved = Channel<Unit>(Channel.CONFLATED)

    override suspend fun writeTo(channel: ByteWriteChannel) {
        if (prefix.isNotEmpty()) channel.writeFully(prefix)
        SystemFileSystem.source(Path(sourcePath)).buffered().use { source ->
            val buffer = ByteArray(IO_CHUNK_BYTES)
            while (true) {
                val read = source.readAtMostTo(buffer, 0, buffer.size)
                if (read <= 0) break
                channel.writeFully(buffer, 0, read)
                moved.trySend(Unit)
            }
        }
        if (suffix.isNotEmpty()) channel.writeFully(suffix)
    }
}
