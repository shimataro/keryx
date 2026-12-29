package works.merc.keryx.app.domain

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudDownloadNotSavedException
import works.merc.keryx.app.core.CloudDownloadTooLargeException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_BODY_FETCH_MAX_REFUSED
import works.merc.keryx.app.core.KS_RECEIVE_MAX_GZ_BYTES
import works.merc.keryx.app.core.KeryxException
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.runCatchingUnlessCancelled
import works.merc.keryx.app.core.SYNC_STATE_KS_UNUSABLE_BODY_FILES
import works.merc.keryx.app.core.valueOrElse
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.local.articleVisibleSql
import works.merc.keryx.app.data.local.db.Sync_stateQueries
import works.merc.keryx.app.platform.BodyFiles
import works.merc.keryx.app.platform.BodyPiece
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.platform.StoredBody
import works.merc.keryx.app.platform.TransportValidation

/**
 * Fetches the text of the bodies articles name (`articles.body_hash`) and this device does not hold, from the body files
 * (`ks_body_location`) that keep them.
 *
 * Only a visible article's body is fetched, unless the user asks for all of them: a hidden one waits until the article is
 * visible again, or until its file may go ([fetchLeaving]). A body is found and
 * stored by its hash alone, never by article id or feed, so it reaches the right rows whatever they were re-keyed to
 * meanwhile, and a row that names another body by then is left alone. What cannot be had — a file not there, damaged,
 * not reachable — leaves the articles wanting it, which the next call sees; nothing here fails a sync.
 */
internal class BodyFetcher(
    private val driver: SqlDriver,
    private val tempDir: String,
    private val clock: Clock,
    private val testHook: () -> (suspend (SyncHookPoint, String) -> Unit)? = { null },
    /** Most body bytes stored in one transaction, so the write lock is held briefly; for tests to lower. */
    private val batchMaxBytes: Int = BATCH_MAX_BYTES,
) {
    private val transacter = object : TransacterImpl(driver) {}
    private val syncState = Sync_stateQueries(driver)

    private val _storedBodies = MutableStateFlow(0)

    /**
     * Grows with every commit that stored bodies: what the reader of an article awaiting its text watches. The listeners of
     * `articles` are not told for each — no list or count shows a body, and a device that joins stores hundreds of files —
     * but once by whoever indexes what was stored, for a search that is showing.
     */
    val storedBodies: StateFlow<Int> = _storedBodies

    /** Where one piece of a body is kept. */
    private data class Place(val seq: Long, val count: Long, val pack: BodyFileName)

    /** One call's body files: those unpacked and checked, by name, and those that could not be had. */
    private inner class Files(
        private val cloud: CloudStorage,
        val listed: Map<BodyFileName, CloudFileEntry>,
        /** What the temporary files are named by; a call that can run beside another one has its own. */
        private val prefix: String = "ks-bodies",
        /** Not to be tried: taken as failed already. */
        skipped: Set<BodyFileName> = emptySet(),
        /** Called with the listed copy of a file whose contents this build cannot use. */
        private val onUnusable: (BodyFileName, CloudFileEntry, damaged: Boolean) -> Unit = { _, _, _ -> },
        /** The files known not to be had for a long time ([FailedDownloads]): one failing again keeps no other from being tried. */
        private val unobtainable: Set<BodyFileName> = emptySet(),
        /** Called, after [onUnusable], with a listed file that is damaged: no build can use it, whoever downloads it. */
        private val onCorrupt: suspend (BodyFileName) -> Unit = {},
    ) {
        val unpacked = mutableMapOf<BodyFileName, String>()
        val failed = skipped.toMutableSet()

        /** By body: the places whose file, though it could be had, does not hold the piece they say. */
        val rejected = mutableMapOf<String, MutableSet<Place>>()

        /** By body: the places whose pieces, all there, did not make it up together. Which one is wrong is not known. */
        val mismatched = mutableMapOf<String, MutableSet<List<Place>>>()

        /** Set once so many files were [refused] that the next one would be as well: no further one is tried. */
        var blocked = false
            private set

        /** How many files could not be had for now: not downloaded, though not known to be gone, or not saved or checked here. */
        var refused = 0
            private set

        /** Why a file could not be had, as far as that says more than that it is not there; the latest one. */
        var problem: BodyProblem? = null
            private set

        /** By file: why it could not be had, where that may be gone at the next try. */
        val passing = mutableMapOf<BodyFileName, BodyProblem>()
        private var next = 0

        /** The unpacked file, downloading it first; `null` when it cannot be had. */
        suspend fun get(name: BodyFileName): String? {
            unpacked[name]?.let { return it }
            val path = FileIO.join(tempDir, "$prefix-${next++}.db")
            var valid = false
            try {
                valid = download(name, path)
                if (valid) unpacked[name] = path else failed += name
            } finally {
                deleteBestEffort("$path.gz")
                if (!valid) deleteDbBestEffort(path)
            }
            return if (valid) path else null
        }

        private suspend fun download(name: BodyFileName, path: String): Boolean {
            // Whether another copy of the name was reached than the listed one, about which its contents say nothing.
            var another = false
            // A file failing its check is downloaded once more, as every sync file is.
            repeat(2) {
                val entry = listed[name]
                if (entry != null && entry.size > KS_RECEIVE_MAX_GZ_BYTES) {
                    Log.warn(TAG, "Sync: body file $name is of ${entry.size} bytes, more than any has; it is not downloaded")
                    return false
                }
                val downloaded = if (entry != null) cloud.downloadListed(entry, "$path.gz", onFound = { another = true }) else cloud.download(cloudPathOf(name.fileName), "$path.gz")
                if (downloaded is Result.Err) {
                    if (downloaded.exception is CloudDownloadNotSavedException) {
                        Log.warn(TAG, "Sync: body file $name could not be saved; the next sync tries again: ${downloaded.exception.message}")
                        return refusedFor(name, BodyProblem.LOCAL_FAULT)
                    }
                    if (downloaded.exception is CloudDownloadTooLargeException) {
                        // Larger than the listing told, if it told: every try is cut off at the same place.
                        Log.warn(TAG, "Sync: body file $name is larger than any has: ${downloaded.exception.message}")
                        if (entry != null && !another) onUnusable(name, entry, false)
                        return false
                    }
                    // Not there is this file's failure alone. Any other may be, even if the storage does not answer for it at
                    // all, but not that of several in one call.
                    val lookup = cloud.metadata(cloudPathOf(name.fileName))
                    if (lookup !is Result.Ok || lookup.value != null) {
                        val failure = (lookup as? Result.Err)?.exception ?: downloaded.exception
                        refusedFor(name, if (failure is CloudAuthException) BodyProblem.SIGN_IN_NEEDED else BodyProblem.UNREACHABLE)
                    }
                    Log.warn(TAG, "Sync: body file $name could not be downloaded; the next sync tries again: ${downloaded.exception.message}")
                    return false
                }
                val verdict = try {
                    unpackSyncFile("$path.gz", path, name.hash, SyncFileLimits.PART).let {
                        if (it.isEmpty()) BodyFiles.validate(path, name) else TransportValidation.Corrupt(it)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A local fault (a disk with no room for this file, say).
                    Log.warn(TAG, "Sync: body file $name could not be unpacked; the next sync tries again", e)
                    return refusedFor(name, BodyProblem.LOCAL_FAULT)
                }
                if (verdict == TransportValidation.Valid) return true
                if (verdict is TransportValidation.Undetermined) {
                    // Not shown to be the file's fault.
                    Log.warn(TAG, "Sync: body file $name could not be checked; the next sync tries again: ${verdict.reason}")
                    return refusedFor(name, BodyProblem.LOCAL_FAULT)
                }
                if (verdict is TransportValidation.TooNew) {
                    problem = BodyProblem.NEWER_VERSION
                    Log.warn(TAG, "Sync: body file $name is of version ${verdict.version}, which only a newer build reads")
                    if (entry != null && !another) onUnusable(name, entry, false)
                    return false
                }
                val problem = verdict.toString()
                Log.warn(TAG, "Sync: body file $name failed its check: $problem")
            }
            listed[name]?.takeIf { !another }?.let {
                onUnusable(name, it, true)
                onCorrupt(name)
            }
            return false
        }

        /** A failure that may be this file's alone — another can be smaller, say — but not that of several in one call. */
        private fun refusedFor(name: BodyFileName, why: BodyProblem): Boolean {
            problem = why
            if (why == BodyProblem.UNREACHABLE && name in unobtainable) return false
            passing[name] = why
            if (++refused >= KS_BODY_FETCH_MAX_REFUSED) blocked = true
            return false
        }

        fun discard(names: Collection<BodyFileName>) {
            for (name in names) unpacked.remove(name)?.let(::deleteDbBestEffort)
        }
    }

    /**
     * Fetches every body a visible article wants — with [hiddenToo], any article —, the newest articles' first, one body file
     * after another, and returns whether it stored any (the caller then indexes them). [mayTransfer] is asked before each download; once it says no,
     * the rest waits. A file whose contents were found unusable is not downloaded again until that may have changed
     * ([UnusableBodyFiles]); this alone goes by it, never [fetchOne], [read], or whether a body is lost.
     * [reread] is asked for more places when a body has none that can be used, and returns whether it looked at anything new.
     * [onCorrupt] is told of each listed file whose contents are not what its name says, in two downloads.
     */
    suspend fun fetchWanted(
        cloud: CloudStorage,
        listed: Map<BodyFileName, CloudFileEntry>,
        mayTransfer: suspend () -> Boolean,
        reread: suspend () -> Boolean = { false },
        hiddenToo: Boolean = false,
        onCorrupt: suspend (BodyFileName) -> Unit = {},
    ): Boolean {
        if (wanted(hiddenToo).isEmpty()) return false
        val unusable = unusableFiles(listed).toMutableMap()
        val files = Files(
            cloud,
            listed,
            skipped = unusable.keys.toSet(),
            onUnusable = { name, entry, damaged ->
                unusable[name] = UnusableBodyFiles.Copy(entry.rev, entry.size, BodyFileSchema.VERSION, clock.nowMillis(), damaged)
                saveUnusableFiles(damagedCopies(listed) + unusable)
            },
            onCorrupt = onCorrupt,
        )
        // The bodies settled in this call: found as their hash names them, and stored where still wanted.
        val settled = mutableSetOf<String>()
        try {
            var stored = false
            while (true) {
                val pass = Pass(files, places(), settled)
                stored = pass.run(wanted(hiddenToo) - settled, mayTransfer) || stored
                if (pass.stopped && !files.blocked || (wanted(hiddenToo) - settled).isEmpty()) return stored
                // Also after too many refusals: files refused at every sync must not keep the other places from ever being
                // known. They are used from the next sync on.
                if (!reread() || files.blocked) return stored
            }
        } finally {
            files.discard(files.unpacked.keys.toList())
        }
    }

    /**
     * The recorded [UnusableBodyFiles] that still apply to what is [listed]; the others are dropped from the record. Best effort,
     * as [saveUnusableFiles]: a record that cannot be read is taken as empty.
     */
    private fun unusableFiles(listed: Map<BodyFileName, CloudFileEntry>): Map<BodyFileName, UnusableBodyFiles.Copy> {
        val stored = runCatchingUnlessCancelled { syncState.get(SYNC_STATE_KS_UNUSABLE_BODY_FILES).executeAsOneOrNull() }
            .onFailure { Log.warn(TAG, "The record of unusable body files could not be read; they are downloaded once more", it) }
            .getOrNull() ?: return emptyMap()
        val now = clock.nowMillis()
        val kept = UnusableBodyFiles.decode(stored).filter { (name, copy) -> copy.stillApplies(listed[name], now) || copy.isDamaged(listed[name]) }
        if (kept.isEmpty() || UnusableBodyFiles.encode(kept) != stored) saveUnusableFiles(kept)
        return kept.filter { (name, copy) -> copy.stillApplies(listed[name], now) }
    }

    /** The files of [listed] this device has found damaged, whether or not a marker tells the others. */
    fun damagedFiles(listed: Map<BodyFileName, CloudFileEntry>): Set<BodyFileName> = damagedCopies(listed).keys

    private fun damagedCopies(listed: Map<BodyFileName, CloudFileEntry>): Map<BodyFileName, UnusableBodyFiles.Copy> =
        runCatchingUnlessCancelled { UnusableBodyFiles.decode(syncState.get(SYNC_STATE_KS_UNUSABLE_BODY_FILES).executeAsOneOrNull()) }
            .onFailure { Log.warn(TAG, "The record of unusable body files could not be read", it) }
            .getOrDefault(emptyMap())
            .filter { (name, copy) -> copy.isDamaged(listed[name]) }

    /** Records [files] as the unusable ones. It only spares downloads, so a failure is logged and costs no more than them. */
    private fun saveUnusableFiles(files: Map<BodyFileName, UnusableBodyFiles.Copy>) {
        runCatchingUnlessCancelled {
            if (files.isEmpty()) syncState.delete(SYNC_STATE_KS_UNUSABLE_BODY_FILES)
            else syncState.upsert(SYNC_STATE_KS_UNUSABLE_BODY_FILES, UnusableBodyFiles.encode(files))
        }.onFailure { Log.warn(TAG, "The unusable body files could not be recorded; the next sync downloads them once more", it) }
    }

    /**
     * What [fetchLeaving] did: whether it [stored] any body, why one it left could not be had for now, if that is why, and the
     * files the storage did not hand out ([refused]).
     */
    class FetchedLeaving(val stored: Boolean, val failure: KeryxException?, val refused: Set<BodyFileName> = emptySet())

    /**
     * Fetches every body some article wants, a hidden one's included, that is not wholly in files of [staying], from wherever
     * it is known to be. One whose files are gone, unusable or [unobtainable] is left without a failure: trying again would find the same.
     */
    suspend fun fetchLeaving(
        cloud: CloudStorage,
        listed: Map<BodyFileName, CloudFileEntry>,
        staying: Set<BodyFileName>,
        unobtainable: Set<BodyFileName> = emptySet(),
        mayTransfer: suspend () -> Boolean,
    ): FetchedLeaving {
        val leaving = lacking(staying)
        if (leaving.isEmpty()) return FetchedLeaving(stored = false, failure = null)
        val files = Files(cloud, listed, unobtainable = unobtainable)
        try {
            val places = places()
            val stored = Pass(files, places, mutableSetOf()).run(leaving, mayTransfer)
            val left = lacking(staying)
            // A file refused does not matter once another one had its bodies. After too many, the rest was not tried.
            val problem = when {
                left.isEmpty() -> null
                files.blocked -> files.passing.values.last()
                else -> left.firstNotNullOfOrNull { hash -> places[hash].orEmpty().firstNotNullOfOrNull { files.passing[it.pack] } }
            }
            val failure = when (problem) {
                null -> null
                BodyProblem.SIGN_IN_NEEDED -> CloudAuthException("A body file about to go could not be read")
                else -> CloudStorageException("A body file about to go could not be read")
            }
            return FetchedLeaving(stored, failure, files.passing.filterValues { it == BodyProblem.UNREACHABLE }.keys.toSet())
        } finally {
            files.discard(files.unpacked.keys.toList())
        }
    }

    /**
     * Fetches the body [hash] alone, from the places known of it, and returns `null` once it is held (or no article wants
     * it any more), else why it could not be had; a failure of this device's own is logged and told as one. The other
     * bodies wanted that its file holds are stored as well, behind it. Safe to run beside a sync: what is stored is found by
     * its hash, in one transaction, and both store the same.
     *
     * [onStore] is called with the hashes right before each commit that stores something, and [onStored] right after it, before
     * anyone is told of it: whoever asked need not wait for the other bodies, and may be gone by the very change it sees —
     * as early as between the commit and [onStored], when it reads the database for another reason.
     */
    suspend fun fetchOne(cloud: CloudStorage, hash: String, onStore: (Set<String>) -> Unit, onStored: (Set<String>) -> Unit): BodyProblem? {
        val files = Files(cloud, emptyMap(), "ks-opened-body-${opened.updateAndGet { it + 1 }}")
        return try {
            runCatchingUnlessCancelled {
                if (isWanted(hash)) Pass(files, places(hash), mutableSetOf(), onStore, onStored).run(listOf(hash)) { true }
                if (isWanted(hash)) files.problem ?: BodyProblem.NOT_FOUND else null
            }.getOrElse { e ->
                Log.warn(TAG, "An opened article's text could not be fetched; the next sync tries again", e)
                BodyProblem.LOCAL_FAULT
            }
        } finally {
            files.discard(files.unpacked.keys.toList())
        }
    }

    /** How many times [fetchOne] was called. */
    private val opened = MutableStateFlow(0)

    /**
     * Downloads the body file [name], [listed], and hands the bodies [hashes] to [action], some at a time. Returns whether
     * all of them were in it, or the failure of [action]; a file that cannot be had is logged ([Files.get]) and no failure.
     */
    suspend fun read(
        cloud: CloudStorage,
        name: BodyFileName,
        listed: CloudFileEntry,
        hashes: Collection<String>,
        action: suspend (List<StoredBody>) -> Result<Unit>,
    ): Result<Boolean> {
        val files = Files(cloud, mapOf(name to listed))
        try {
            val path = files.get(name) ?: return Result.Ok(false)
            val wanted = hashes.toSet()
            val whole = wholeIn(path) { it in wanted }
            forEachBatch(path, whole) { batch -> action(batch.filter { it.matches }).valueOrElse { return it } }
            return Result.Ok(whole.size == wanted.size)
        } finally {
            files.discard(listOf(name))
        }
    }

    /**
     * Hands those of the bodies [hashes] whose places are known, in files other than the [lost] ones, to [action], one at a time.
     * A file [listed] does not show is asked for by name: the listing may only lag. Returns whether every file needed for that
     * could be had or is of no use to anyone — not so one only a newer build reads —, `null` once [mayTransfer] says no, or the
     * failure of [action].
     */
    suspend fun readFrom(
        cloud: CloudStorage,
        listed: Map<BodyFileName, CloudFileEntry>,
        lost: Set<BodyFileName>,
        hashes: Collection<String>,
        mayTransfer: suspend () -> Boolean,
        action: suspend (List<StoredBody>) -> Result<Unit>,
    ): Result<Boolean?> {
        val files = Files(cloud, listed, skipped = lost)
        val places = hashes.associateWith { hash -> places(hash)[hash].orEmpty() }
        try {
            // Those of one file after another, so that it is downloaded once.
            for (hash in hashes.sortedBy { hash -> places.getValue(hash).minOfOrNull { it.pack.fileName }.orEmpty() }) {
                while (!files.blocked) {
                    currentCoroutineContext().ensureActive()
                    val chosen = choose(hash, places.getValue(hash), files) ?: break
                    val packs = chosen.map { it.pack }.toSet()
                    files.discard(files.unpacked.keys - packs)
                    for (pack in packs) {
                        if (pack in files.unpacked) continue
                        if (!mayTransfer()) return Result.Ok(null)
                        files.get(pack) ?: break
                    }
                    if (!packs.all { it in files.unpacked }) continue
                    val body = assemble(hash, chosen, files)?.takeIf { it.matches } ?: continue
                    action(listOf(body)).valueOrElse { return it }
                    break
                }
            }
            return Result.Ok(files.problem == null)
        } finally {
            files.discard(files.unpacked.keys.toList())
        }
    }

    /**
     * The body [hash] out of its pieces at [chosen], whose files are all at hand; `null`, with what is wrong with these places
     * noted so that [choose] gives others, when they do not make up the one its hash names.
     */
    private fun assemble(hash: String, chosen: List<Place>, files: Files): StoredBody? {
        val bytes = chosen.map { place ->
            val path = files.unpacked.getValue(place.pack)
            BodyFiles.pieces(path).singleOrNull { it.hash == hash && it.seq == place.seq && it.count == place.count }?.let { it to path }
        }
        val pieces = bytes.filterNotNull().toMap()
        val body = if (pieces.size == chosen.size) BodyFiles.assemble(pieces.keys.toList()) { BodyFiles.readPiece(pieces.getValue(it), it) } else null
        if (body?.matches == true) return body
        Log.warn(TAG, "Sync: the pieces of body $hash do not make it up; trying its other places")
        val absent = chosen.filterIndexed { i, _ -> bytes[i] == null }
        if (absent.isNotEmpty()) files.rejected.getOrPut(hash) { mutableSetOf() } += absent
        else files.mismatched.getOrPut(hash) { mutableSetOf() } += listOf(chosen)
        return null
    }

    /** The bodies [wanted] accepts that the file at [path] holds whole, each as its pieces in order. */
    private fun wholeIn(path: String, wanted: (String) -> Boolean): List<List<BodyPiece>> =
        BodyFiles.pieces(path).filter { wanted(it.hash) }.groupBy { it.hash to it.count }.values
            .filter { it.size.toLong() == it.first().count }.distinctBy { it.first().hash }

    /** Reads [bodies] ([wholeIn]) from the file at [path], as many at once as [batchMaxBytes] allows and at least one. */
    private inline fun forEachBatch(path: String, bodies: List<List<BodyPiece>>, action: (List<StoredBody>) -> Unit) {
        var from = 0
        while (from < bodies.size) {
            var until = from
            var bytes = 0L
            while (until < bodies.size && (until == from || bytes + bodies[until].first().size <= batchMaxBytes)) {
                bytes += bodies[until++].first().size
            }
            val batch = mutableListOf<StoredBody>()
            BodyFiles.forEachBody(path, bodies.subList(from, until)) { batch += it }
            action(batch)
            from = until
        }
    }

    /** One walk over the wanted bodies with the [places] known when it began; what it settles is added to [settled]. */
    private inner class Pass(
        private val files: Files,
        private val places: Map<String, List<Place>>,
        private val settled: MutableSet<String>,
        private val onStore: (Set<String>) -> Unit = {},
        private val onStored: (Set<String>) -> Unit = {},
    ) {
        /** Set when no further file can be had now: the network does not allow it, or the storage is not reachable. */
        var stopped = false
            private set

        private var stored = false

        suspend fun run(wanted: List<String>, mayTransfer: suspend () -> Boolean): Boolean {
            var order = if (files.refused > 0) wanted.shuffled() else wanted
            var lastUse = lastUse(order)
            var index = 0
            while (index < order.size) {
                currentCoroutineContext().ensureActive()
                val hash = order[index]
                val refusedBefore = files.refused
                fetch(hash, mayTransfer)
                if (stopped) break
                // From a refusal on, everything goes in any order, this body's other places among the rest ([choose] mixes
                // them as well): in a fixed one, the same files refused at every sync would stop each at the same place,
                // and never let it reach the others.
                if (files.refused > refusedBefore) {
                    order = order.subList(0, index + 1) + (order.subList(index + 1, order.size) + hash).shuffled()
                    lastUse = lastUse(order)
                }
                files.discard(files.unpacked.keys.filter { (lastUse[it] ?: -1) <= index })
                index++
            }
            return stored
        }

        /** Until which body of [order] a file is kept: the last one with a piece of several in it. Whole ones are stored at once. */
        private fun lastUse(order: List<String>): Map<BodyFileName, Int> = buildMap {
            order.forEachIndexed { i, hash -> places[hash].orEmpty().filter { it.count > 1 }.forEach { put(it.pack, i) } }
        }

        /**
         * Stores [hash] from the first places whose files can all be had, unless an earlier body's file already did. A refused
         * file ends it for now: the others get their turn before another place is tried ([run]).
         */
        private suspend fun fetch(hash: String, mayTransfer: suspend () -> Boolean) {
            val refusedBefore = files.refused
            while (hash !in settled && files.refused == refusedBefore) {
                val chosen = choose(hash, places[hash].orEmpty(), files) ?: return
                val fetched = mutableMapOf<BodyFileName, String>()
                for (pack in chosen.map { it.pack }.distinct()) {
                    if (pack in files.unpacked) continue
                    stopped = !mayTransfer()
                    if (stopped) break
                    fetched[pack] = files.get(pack) ?: break
                }
                stopped = stopped || files.blocked
                val complete = chosen.all { it.pack in files.unpacked }
                if (complete && chosen.size > 1) storePieced(hash, chosen)
                for ((pack, path) in fetched) storeWhole(pack, path, first = hash)
                if (stopped) return
                if (complete && chosen.size == 1 && hash !in settled) storePieced(hash, chosen)
            }
        }

        /**
         * Stores every wanted body [pack] (unpacked at [path]) holds whole, [first] on its own before the others. A hidden
         * article's is stored too: it costs no transfer.
         */
        private suspend fun storeWhole(pack: BodyFileName, path: String, first: String) {
            val pieces = wholeIn(path) { it !in settled }
            val wanted = wantedOf(pieces.map { it.first().hash })
            val (now, others) = pieces.filter { it.first().hash in wanted }.partition { it.first().hash == first }
            for (bodies in listOf(now, others)) forEachBatch(path, bodies) { store(pack, it) }
        }

        /**
         * Stores the body [hash], cut into the pieces at [chosen], whose files are all at hand — or notes what is wrong with
         * these places, so that [choose] gives others ([assemble]).
         */
        private suspend fun storePieced(hash: String, chosen: List<Place>) {
            assemble(hash, chosen, files)?.let { store(chosen.first().pack, listOf(it)) }
        }

        private suspend fun store(pack: BodyFileName, bodies: List<StoredBody>) {
            val sound = bodies.filter { body -> body.matches.also { if (!it) Log.warn(TAG, "Sync: a body in $pack is not the one ${body.hash} names") } }
            if (sound.isEmpty()) return
            currentCoroutineContext().ensureActive()
            testHook()?.invoke(SyncHookPoint.BEFORE_BODY_STORE, pack.fileName)
            val hashes = sound.mapTo(mutableSetOf()) { it.hash }
            onStore(hashes)
            if (storeInRows(sound)) {
                testHook()?.invoke(SyncHookPoint.AFTER_BODY_STORE, pack.fileName)
                onStored(hashes)
                _storedBodies.update { it + 1 }
                stored = true
            }
            settled += hashes
        }
    }

    /**
     * One place for each piece of the body [hash], all of the same cut, out of [places]: none in a file that could not be had
     * or that lacks the piece, and not all of them together found not to make the body up. `null` when there is no such
     * choice (left), or after [MAX_MISMATCHES] that did not. A place the listing shows is preferred — one it does not show may
     * be gone — until a file was refused: from then on they are taken in any order ([Pass.run]).
     */
    private fun choose(hash: String, places: List<Place>, files: Files): List<Place>? {
        val rejected = files.rejected[hash].orEmpty()
        val mismatched = files.mismatched[hash].orEmpty()
        if (mismatched.size >= MAX_MISMATCHES) return null
        val order = compareBy<Place>({ it.pack !in files.listed }, { it.pack.fileName })
        return places.filter { it.pack !in files.failed && it !in rejected }.groupBy { it.count }.toList().sortedBy { it.first }
            .firstNotNullOfOrNull { (count, cut) ->
                val bySeq = cut.groupBy { it.seq }
                if (bySeq.size.toLong() != count) return@firstNotNullOfOrNull null
                val options = bySeq.entries.sortedBy { it.key }.map { if (files.refused > 0) it.value.shuffled() else it.value.sortedWith(order) }
                combinations(options).firstOrNull { it !in mismatched }
            }
    }

    /**
     * Every way to take one place of each of [options], from the first ones on: those with fewer others taken come first,
     * since one wrong piece is likelier than several.
     */
    private fun combinations(options: List<List<Place>>): Sequence<List<Place>> = sequence {
        for (others in 0..options.count { it.size > 1 }) yieldWith(others, options, options.map { it.first() }, from = 0)
    }

    /** [taken] with [others] of its places from the index [from] on replaced, in every way. */
    private suspend fun SequenceScope<List<Place>>.yieldWith(others: Int, options: List<List<Place>>, taken: List<Place>, from: Int) {
        if (others == 0) return yield(taken)
        for (i in from until options.size) {
            for (other in options[i].drop(1)) {
                yieldWith(others - 1, options, taken.toMutableList().also { it[i] = other }, i + 1)
            }
        }
    }

    /**
     * Stores each of [bodies] in the rows that name it and do not hold it, in one transaction, and registers them for the
     * search index. Wrapped in `sync_merging`, so nothing is recorded in the outbox: every device can fetch the same.
     * Returns whether any row changed.
     */
    private fun storeInRows(bodies: List<StoredBody>): Boolean =
        transacter.transactionWithResult {
            driver.execute(null, "INSERT INTO sync_merging (flag) VALUES (1);", 0)
            var rows = 0L
            for (body in bodies) {
                driver.execute(null, "INSERT OR IGNORE INTO ks_search_pending (rowid) SELECT rowid FROM articles WHERE $WANTED AND body_hash = ?;", 1) {
                    bindString(0, body.hash)
                }
                // Cast from bytes, so the text is stored exactly as hashed on every platform.
                rows += driver.execute(
                    null,
                    "UPDATE articles SET content = CAST(? AS TEXT), summary = CAST(? AS TEXT), held_body_hash = body_hash " +
                        "WHERE $WANTED AND body_hash = ?;",
                    3,
                ) {
                    bindBytes(0, body.bytes.takeIf { body.kind == ArticleBody.KIND_CONTENT })
                    bindBytes(1, body.bytes.takeIf { body.kind == ArticleBody.KIND_SUMMARY })
                    bindString(2, body.hash)
                }.value
            }
            if (rows > 0) driver.execute(null, MARK_INDEX_PENDING_SQL, 0)
            driver.execute(null, "DELETE FROM sync_merging;", 0)
            rows > 0
        }

    /**
     * The bodies visible articles want — with [hiddenToo], all articles —, the newest article's first. The index is named: for the order, SQLite would otherwise
     * walk every article by `idx_articles_published`, through the text of each, at every sync that finds nothing to fetch.
     */
    private fun wanted(hiddenToo: Boolean): List<String> = strings(
        "SELECT body_hash FROM articles INDEXED BY idx_articles_body_wanted WHERE $WANTED ${if (hiddenToo) "" else "AND ${articleVisibleSql()}"} " +
            "ORDER BY published_at DESC, created_at DESC, id;",
    ).distinct()

    /** Those of [hashes] some article wants, a hidden one included. */
    private fun wantedOf(hashes: List<String>): Set<String> = buildSet {
        for (chunk in hashes.chunked(HASH_CHUNK)) {
            addAll(
                strings("SELECT DISTINCT body_hash FROM articles WHERE $WANTED AND body_hash IN (${chunk.joinToString { "?" }});", chunk.size) {
                    chunk.forEachIndexed(::bindString)
                },
            )
        }
    }

    private fun isWanted(hash: String): Boolean = driver.executeQuery(
        null,
        "SELECT 1 FROM articles WHERE $WANTED AND body_hash = ? LIMIT 1;",
        { cursor -> QueryResult.Value(cursor.next().value) },
        1,
    ) { bindString(0, hash) }.value

    /** Whether a body some article wants, a hidden one's included, is not wholly in files of [listed] as far as is known. */
    fun lacksPlace(listed: Set<BodyFileName>): Boolean = lacking(listed).isNotEmpty()

    /** The bodies some article wants, a hidden one's included, that are not wholly in files of [listed] as far as is known. */
    private fun lacking(listed: Set<BodyFileName>): List<String> {
        val wanted = strings("SELECT DISTINCT body_hash FROM articles WHERE $WANTED;")
        if (wanted.isEmpty()) return emptyList()
        val places = places()
        return wanted.filter { hash ->
            places[hash].orEmpty().filter { it.pack in listed }.groupBy { it.count }
                .none { (count, cut) -> cut.distinctBy { it.seq }.size.toLong() == count }
        }
    }

    /** The places of every wanted body, or of [hash] alone. */
    private fun places(hash: String? = null): Map<String, List<Place>> {
        val places = mutableMapOf<String, MutableList<Place>>()
        driver.executeQuery(
            null,
            "SELECT hash, seq, count, pack FROM ks_body_location WHERE hash " +
                if (hash != null) "= ?;" else "IN (SELECT body_hash FROM articles WHERE $WANTED);",
            { cursor ->
                while (cursor.next().value) {
                    val pack = BodyFileName.parse(cursor.getString(3)!!) ?: continue
                    places.getOrPut(cursor.getString(0)!!) { mutableListOf() } += Place(cursor.getLong(1)!!, cursor.getLong(2)!!, pack)
                }
                QueryResult.Unit
            },
            if (hash != null) 1 else 0,
        ) { if (hash != null) bindString(0, hash) }
        return places
    }

    private fun strings(sql: String, parameters: Int = 0, binders: SqlPreparedStatement.() -> Unit = {}): List<String> = driver.executeQuery(
        null,
        sql,
        { cursor -> QueryResult.Value(buildList { while (cursor.next().value) add(cursor.getString(0)!!) }) },
        parameters,
        binders,
    ).value

    private companion object {
        const val TAG = "BodyFetcher"
        const val BATCH_MAX_BYTES = 4 * 1024 * 1024

        /**
         * How many choices of places that do not make a body up are tried in one call: each reads the whole body, and their
         * number grows exponentially with its pieces. It takes files whose pieces are wrong although the files are as written.
         */
        const val MAX_MISMATCHES = 64
        /** Most hashes bound in one query. */
        const val HASH_CHUNK = 500

        /** A row naming a body it does not hold; exactly the terms of `idx_articles_body_wanted`. */
        const val WANTED = "body_hash IS NOT NULL AND held_body_hash IS NOT body_hash"
    }
}
