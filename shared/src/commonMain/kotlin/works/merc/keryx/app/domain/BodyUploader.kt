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
    /** Pieces [from] until [until] of [body]. */
    private class Part(val body: StoredBody, val from: Long, val until: Long)

    /**
     * Uploads [bodies], cut into pieces and spread over files of at most [limits], and returns the files. The pieces a file of
     * [usable] is known to hold are not uploaded again, so a body of many files goes on where it was interrupted. A body an
     * article no longer holds is left out: whoever asked for it looks again.
     */
    suspend fun upload(cloud: CloudStorage, bodies: List<NeededBody>, usable: Set<BodyFileName>, limits: SendLimits): Result<List<BodyFileName>> {
        val uploaded = mutableListOf<BodyFileName>()
        var parts = mutableListOf<Part>()
        var bytes = 0L
        // Filled up to the packed limit, whether or not the text packs well: large bodies are few.
        val room = minOf(limits.packed, limits.unpacked) / 8 * 7
        suspend fun flush(): Result<Unit> {
            if (parts.isEmpty()) return Result.Ok(Unit)
            uploaded += uploadFile(cloud, parts).valueOrElse { return it }
            parts = mutableListOf()
            bytes = 0
            return Result.Ok(Unit)
        }
        for (needed in bodies.distinctBy { it.hash }) {
            val body = read(needed) ?: continue
            val count = BodyFiles.pieceCount(body.bytes.size)
            val there = db.sync_bookkeepingQueries.bodyPieces(needed.hash, count).executeAsList()
                .filter { BodyFileName.parse(it.pack) in usable }.mapTo(mutableSetOf()) { it.seq }
            for (seq in 0 until count) {
                if (seq in there) continue
                val size = minOf(BodyFileSchema.PIECE_BYTES.toLong(), body.bytes.size - seq * BodyFileSchema.PIECE_BYTES)
                if (bytes + size > room) flush().valueOrElse { return it }
                val last = parts.lastOrNull()
                if (last != null && last.body === body && last.until == seq) parts[parts.lastIndex] = Part(body, last.from, seq + 1) else parts += Part(body, seq, seq + 1)
                bytes += size
            }
        }
        flush().valueOrElse { return it }
        return Result.Ok(uploaded)
    }

    /**
     * The body [needed] names as its article holds it now, or `null` when it holds another by now. A text that is not what
     * its name says would make every receiver refuse the whole file, and leaving it out for good would hold up everything
     * after it: the article is made to name the text it holds, as an edit would, and that is what is sent.
     */
    private fun read(needed: NeededBody): StoredBody? = driver.executeQuery(
        null,
        "SELECT body_kind, CAST(COALESCE(content, summary) AS BLOB) FROM articles WHERE id = ? AND body_hash = ? AND held_body_hash = body_hash",
        { cursor -> QueryResult.Value(if (cursor.next().value) StoredBody(needed.hash, cursor.getLong(0)!!, cursor.getBytes(1) ?: ByteArray(0)) else null) },
        2,
    ) {
        bindString(0, needed.articleId)
        bindString(1, needed.hash)
    }.value?.let { body ->
        if (body.matches) return body
        Log.error(TAG, "Sync: article ${needed.articleId} does not hold the body ${needed.hash} it names; naming the one it holds")
        val hash = ArticleBody.hashOf(body.kind, body.bytes)
        driver.execute(null, "UPDATE articles SET body_hash = ?, held_body_hash = ? WHERE id = ? AND body_hash = ? AND held_body_hash = body_hash", 4) {
            bindString(0, hash)
            bindString(1, hash)
            bindString(2, needed.articleId)
            bindString(3, needed.hash)
        }
        null
    }

    private suspend fun uploadFile(cloud: CloudStorage, parts: List<Part>): Result<BodyFileName> {
        currentCoroutineContext().ensureActive()
        val plain = FileIO.join(tempDir, "ks-bodies-send.db")
        val gz = "$plain.gz"
        try {
            val createdAt = clock.nowMillis()
            val name = try {
                BodyFiles.createEmpty(plain, createdAt)
                for (part in parts) BodyFiles.add(plain, part.body, part.from, part.until)
                val hash = checkNotNull(ContentDigest.sha256File(plain)) { "The body file cannot be read" }.lowercase()
                Gzip.compressFile(plain, gz)
                BodyFileName(createdAt, hash.take(TRANSPORT_HASH_HEX_DIGITS))
            } catch (e: Exception) {
                Log.error(TAG, "Building a body file failed", e)
                return Result.Err(CloudStorageException("Building a body file failed: ${e.message}"))
            }
            testHook()?.invoke(SyncHookPoint.BEFORE_BODY_UPLOAD, name.fileName)
            val created = cloud.create(cloudPathOf(name.fileName), gz)
            if (created is Result.Err) {
                // The same name is the same content; but only a lookup says that it is there (as for a send).
                if (created.exception !is SyncConflictException) return created
                if (cloud.metadata(cloudPathOf(name.fileName)).valueOrElse { return it } == null) {
                    return Result.Err(CloudStorageException("The upload of $name conflicted, but no file of that name is there"))
                }
            }
            testHook()?.invoke(SyncHookPoint.AFTER_BODY_UPLOAD, name.fileName)
            db.transaction {
                for (part in parts) {
                    val count = BodyFiles.pieceCount(part.body.bytes.size)
                    for (seq in part.from until part.until) db.sync_bookkeepingQueries.insertBodyLocation(part.body.hash, seq, count, name.fileName)
                }
            }
            Log.info(TAG, "Sync: sent ${parts.size} bodies in $name")
            return Result.Ok(name)
        } finally {
            deleteDbBestEffort(plain)
            deleteBestEffort(gz)
        }
    }

    private companion object {
        const val TAG = "BodyUploader"
    }
}
