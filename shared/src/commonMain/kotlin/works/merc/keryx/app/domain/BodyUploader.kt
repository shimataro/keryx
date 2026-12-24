package works.merc.keryx.app.domain

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.core.TRANSPORT_HASH_HEX_DIGITS
import works.merc.keryx.app.core.valueOrElse
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.local.ArticleBodyReader
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.platform.BodyFiles
import works.merc.keryx.app.platform.ContentDigest
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.platform.Gzip
import works.merc.keryx.app.platform.NeededBody
import works.merc.keryx.app.platform.StoredBody

/**
 * Puts the texts of bodies into body files ([BodyFileSchema]) and records where they are (`ks_body_location`), each file's
 * bodies only once the file is known to be in the cloud. A row naming a body goes out after that, never before.
 */
internal class BodyUploader(
    private val db: KeryxDatabase,
    private val driver: SqlDriver,
    private val tempDir: String,
    private val clock: Clock,
    private val testHook: () -> (suspend (SyncHookPoint, String) -> Unit)? = { null },
) {
    private val bodies = ArticleBodyReader(driver)

    /**
     * Uploads [bodies], cut into pieces and spread over files of at most [limits], and returns the files. The pieces a file of
     * [usable] is known to hold are not uploaded again, so a body of many files goes on where it was interrupted. A body an
     * article no longer holds is left out: whoever asked for it looks again. [gate] is asked before each file.
     */
    suspend fun upload(cloud: CloudStorage, bodies: List<NeededBody>, usable: Set<BodyFileName>, limits: SendLimits, gate: SendGate): Result<Set<BodyFileName>> {
        val run = Run(cloud, usable, limits, gate)
        run.add(bodies).valueOrElse { return it }
        run.flush().valueOrElse { return it }
        return Result.Ok(run.usable - usable)
    }

    /**
     * Uploading bodies handed over a part at a time: files are filled across the calls of [add], and the last one goes with
     * [flush]. [usable] are the files bodies may be in already, those uploaded here added to them.
     */
    inner class Run(private val cloud: CloudStorage, usable: Set<BodyFileName>, private val limits: SendLimits, private val gate: SendGate) {
        val usable: Set<BodyFileName> get() = files
        private val files = usable.toMutableSet()

        /** The files uploaded here, each with its size. */
        val uploaded: Map<BodyFileName, Long> get() = sizes
        private val sizes = mutableMapOf<BodyFileName, Long>()

        private var pieces = mutableListOf<Pair<StoredBody, Long>>()
        private var bytes = 0L

        /** The bodies of [pieces], whose places are not on record yet. */
        private val waiting = mutableSetOf<String>()

        // How much text the next file takes, judged by how the last one packed. An estimate: a file that comes out too large,
        // unpacked or packed, is cut in two ([uploadPieces]).
        private var room = roomFor(limits.packed * FIRST_RATIO)

        private fun roomFor(text: Double): Long = minOf(limits.unpacked / 8 * 7, text.toLong())

        /** Adds the bodies of [needed] that are not in the cloud yet, as their articles hold them now. */
        suspend fun add(needed: List<NeededBody>): Result<Unit> {
            for (part in needed.filter { it.hash !in waiting }.distinctBy { it.hash }.inParts { it.size }) {
                currentCoroutineContext().ensureActive()
                val there = placesOf(part.map { it.hash })
                addStored(read(part.filter { !isThere(there, it.hash, it.size) }), there).valueOrElse { return it }
            }
            return Result.Ok(Unit)
        }

        /** Adds [bodies], each the one its hash names. */
        suspend fun addStored(bodies: List<StoredBody>): Result<Unit> =
            addStored(bodies.filter { it.hash !in waiting }, placesOf(bodies.map { it.hash }))

        private suspend fun addStored(bodies: List<StoredBody>, there: Map<String, Set<Pair<Long, Long>>>): Result<Unit> {
            for (body in bodies) {
                val count = BodyFiles.pieceCount(body.bytes.size)
                for (seq in 0 until count) {
                    if (seq to count in there[body.hash].orEmpty()) continue
                    val size = PIECE_OVERHEAD + minOf(BodyFileSchema.PIECE_BYTES.toLong(), body.bytes.size - seq * BodyFileSchema.PIECE_BYTES)
                    if (bytes + size > room) flush().valueOrElse { return it }
                    pieces += body to seq
                    waiting += body.hash
                    bytes += size
                }
            }
            return Result.Ok(Unit)
        }

        /** Uploads what [add] has left. */
        suspend fun flush(): Result<Unit> {
            if (pieces.isNotEmpty()) {
                val uploaded = uploadPieces(cloud, pieces, limits, gate).valueOrElse { return it }
                sizes += uploaded
                room = roomFor(limits.packed * PACKED_SHARE * bytes / uploaded.values.sum())
            }
            files += sizes.keys
            pieces = mutableListOf()
            waiting.clear()
            bytes = 0
            return Result.Ok(Unit)
        }

        /** Those of [hashes] neither in a file of [usable] nor added since the last [flush]. */
        fun missing(hashes: Collection<String>): Set<String> {
            val there = placesOf(hashes.toList())
            return hashes.filterTo(mutableSetOf()) { hash ->
                hash !in waiting && there[hash].orEmpty().groupBy { it.second }.none { (count, pieces) -> pieces.size.toLong() == count }
            }
        }

        private fun isThere(there: Map<String, Set<Pair<Long, Long>>>, hash: String, size: Long): Boolean {
            val count = BodyFiles.pieceCount(size.toInt())
            return there[hash].orEmpty().count { it.second == count }.toLong() == count
        }

        /** Per hash, the pieces (`seq` of `count`) a file of [usable] is known to hold. */
        private fun placesOf(hashes: List<String>): Map<String, Set<Pair<Long, Long>>> {
            if (files.isEmpty() || hashes.isEmpty()) return emptyMap()
            val places = mutableMapOf<String, MutableSet<Pair<Long, Long>>>()
            for (some in hashes.chunked(IDS_AT_ONCE)) {
                for (row in db.sync_bookkeepingQueries.bodyPlaces(some).executeAsList()) {
                    if (BodyFileName.parse(row.pack) in files) places.getOrPut(row.hash) { mutableSetOf() } += row.seq to row.count
                }
            }
            return places
        }
    }

    /**
     * The bodies [needed] names as their articles hold them now, without those that hold another by now. A text that is not
     * what its name says would make every receiver refuse the whole file, and leaving it out for good would hold up everything
     * after it: the article is made to name the text it holds, as an edit would (its stamp included, or a device that has the
     * wrong name could keep it), and that is what is sent.
     */
    private fun read(needed: List<NeededBody>): List<StoredBody> {
        if (needed.isEmpty()) return emptyList()
        val wanted = needed.associate { it.articleId to it.hash }
        return held(needed.map { it.articleId }).filter { wanted[it.articleId] == it.hash }.mapNotNull { row ->
            // A long text is read in several statements, so a write in between can leave it gone or mixed from two versions:
            // it is taken only if it is what its name says, and judged wrong only by [reread].
            val bytes = row.bytes ?: bodies.readBytesInChunks(row.rowid, ArticleBodyReader.BODY)
            bytes?.let { StoredBody(row.hash, row.kind, it) }?.takeIf { it.matches } ?: reread(row)
        }
    }

    /** The body of an article that holds the one it names; [bytes] is `null` for one too long to be read with others. */
    private class Held(val articleId: String, val rowid: Long, val hash: String, val kind: Long, val bytes: ByteArray?)

    private fun held(articleIds: List<String>): List<Held> = driver.executeQuery(
        null,
        "SELECT id, rowid, body_hash, body_kind, CASE WHEN LENGTH(body) <= ? THEN body END FROM " +
            "(SELECT id, rowid, body_hash, body_kind, CAST(${ArticleBodyReader.BODY} AS BLOB) AS body FROM articles " +
            "WHERE id IN (${articleIds.joinToString { "?" }}) AND held_body_hash = body_hash AND ${ArticleBodyReader.BODY} IS NOT NULL)",
        { cursor ->
            QueryResult.Value(
                buildList {
                    while (cursor.next().value) {
                        add(Held(cursor.getString(0)!!, cursor.getLong(1)!!, cursor.getString(2)!!, cursor.getLong(3)!!, cursor.getBytes(4)))
                    }
                },
            )
        },
        articleIds.size + 1,
    ) {
        bindLong(0, bodies.inlineBodyMaxBytes)
        articleIds.forEachIndexed { index, id -> bindString(index + 1, id) }
    }.value

    /**
     * Reads the body of the article of [row], which did not read as what its name says, once more, now with every other write
     * kept out. If it is not the one it names, the article is made to name what it holds.
     */
    private fun reread(row: Held): StoredBody? = db.transactionWithResult {
        val now = held(listOf(row.articleId)).singleOrNull()?.takeIf { it.hash == row.hash } ?: return@transactionWithResult null
        val bytes = checkNotNull(now.bytes ?: bodies.readBytesInChunks(now.rowid, ArticleBodyReader.BODY)) { "A body vanished within a transaction" }
        val body = StoredBody(now.hash, now.kind, bytes)
        if (body.matches) return@transactionWithResult body
        Log.error(TAG, "Sync: article ${now.articleId} does not hold the body ${now.hash} it names; naming the one it holds")
        val hash = ArticleBody.hashOf(body.kind, body.bytes)
        driver.execute(null, "$RENAME_BODY WHERE id = ?", 4) {
            bindString(0, hash)
            bindString(1, hash)
            bindLong(2, clock.nowMillis())
            bindString(3, now.articleId)
        }
        null
    }

    /** Uploads [pieces] in one file, or in as many as it takes to stay within [limits], and returns them with their sizes. */
    private suspend fun uploadPieces(cloud: CloudStorage, pieces: List<Pair<StoredBody, Long>>, limits: SendLimits, gate: SendGate): Result<Map<BodyFileName, Long>> {
        currentCoroutineContext().ensureActive()
        gate.pass().valueOrElse { return it }
        val plain = FileIO.join(tempDir, "ks-bodies-send.db")
        val gz = "$plain.gz"
        try {
            val createdAt = clock.nowMillis()
            val name = try {
                BodyFiles.createEmpty(plain, createdAt)
                BodyFiles.addAll(plain, pieces)
                val hash = checkNotNull(ContentDigest.sha256File(plain)) { "The body file cannot be read" }.lowercase()
                Gzip.compressFile(plain, gz)
                BodyFileName(createdAt, pieces.size, hash.take(TRANSPORT_HASH_HEX_DIGITS))
            } catch (e: Exception) {
                Log.error(TAG, "Building a body file failed", e)
                return Result.Err(CloudStorageException("Building a body file failed: ${e.message}"))
            }
            if (pieces.size > 1 && (fileSize(plain) > limits.unpacked || fileSize(gz) > limits.packed)) {
                val (first, rest) = pieces.chunked((pieces.size + 1) / 2)
                val uploaded = uploadPieces(cloud, first, limits, gate).valueOrElse { return it }
                return Result.Ok(uploaded + uploadPieces(cloud, rest, limits, gate).valueOrElse { return it })
            }
            testHook()?.invoke(SyncHookPoint.BEFORE_BODY_UPLOAD, name.fileName)
            cloud.createOnce(name.fileName, gz).valueOrElse { return it }
            testHook()?.invoke(SyncHookPoint.AFTER_BODY_UPLOAD, name.fileName)
            db.transaction {
                for ((body, seq) in pieces) {
                    db.sync_bookkeepingQueries.insertBodyLocation(body.hash, seq, BodyFiles.pieceCount(body.bytes.size), name.fileName)
                }
            }
            Log.info(TAG, "Sync: sent ${pieces.size} pieces of bodies in $name")
            return Result.Ok(mapOf(name to fileSize(gz)))
        } finally {
            deleteDbBestEffort(plain)
            deleteBestEffort(gz)
        }
    }

    private companion object {
        const val RENAME_BODY =
            "UPDATE articles SET body_hash = ?, held_body_hash = ?, body_updated_at = MAX(?, COALESCE(body_updated_at, 0) + 1)"

        const val TAG = "BodyUploader"

        /** About what a piece takes in a file beside its bytes. */
        const val PIECE_OVERHEAD = 200L

        /** How many times smaller text is taken to pack until a file has shown it. */
        const val FIRST_RATIO = 2.0

        /** How much of the packed limit a file is meant to fill: not all of it, since no two files pack quite alike. */
        const val PACKED_SHARE = 0.9
    }
}

/** How many bodies, and about how many bytes of them, are read together. */
private const val IDS_AT_ONCE = 200
private const val READ_AT_ONCE = 4L * 1024 * 1024

/** Cut so that the bodies of one part, each of about [size] bytes, are read together. */
internal fun <T> List<T>.inParts(size: (T) -> Long): List<List<T>> {
    val parts = mutableListOf<MutableList<T>>()
    var bytes = 0L
    for (body in this) {
        if (parts.isEmpty() || parts.last().size == IDS_AT_ONCE || bytes + size(body) > READ_AT_ONCE) {
            parts += mutableListOf<T>()
            bytes = 0
        }
        parts.last() += body
        bytes += size(body)
    }
    return parts
}

/**
 * Creates the file [name] from [path]. A conflict is taken to mean the file is already there (the same name is the same
 * content) only once `metadata` finds it: a storage can answer a conflict when it wrote nothing (a lock, a throttled or
 * refused write), and what is taken for sent then would never reach the cloud. A lookup that lags behind the write and
 * answers "absent" only postpones the send to the next sync.
 */
internal suspend fun CloudStorage.createOnce(name: String, path: String): Result<Unit> {
    val created = create(cloudPathOf(name), path)
    if (created is Result.Err) {
        if (created.exception !is SyncConflictException) {
            Log.error("CloudStorage", "Sync: upload of $name failed: ${created.exception.message}")
            return created
        }
        val found = metadata(cloudPathOf(name)).valueOrElse {
            Log.error("CloudStorage", "Sync: upload of $name conflicted and looking it up failed: ${it.exception.message}")
            return it
        }
        if (found == null) {
            Log.error("CloudStorage", "Sync: upload of $name conflicted, but no file of that name is there")
            return Result.Err(CloudStorageException("The upload of $name conflicted, but no file of that name is there"))
        }
    }
    return Result.Ok(Unit)
}
