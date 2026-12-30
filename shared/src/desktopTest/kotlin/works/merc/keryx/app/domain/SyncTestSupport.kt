package works.merc.keryx.app.domain

import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CLOUD_DB_GZ_PATH
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.HtmlText
import works.merc.keryx.app.core.MAX_SYNC_DB_SIZE_BYTES
import works.merc.keryx.app.core.MeteredSyncMode
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.platform.FakeNetworkConditionMonitor
import kotlinx.coroutines.flow.MutableStateFlow
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_GENERATION
import works.merc.keryx.app.core.SYNC_STATE_KS_POINTER
import works.merc.keryx.app.core.SYNC_STATE_KS_POINTER_REV_EARLIER
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.core.TRANSPORT_HASH_HEX_DIGITS
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.data.cloud.CloudFileMeta
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.cloud.ReservedCreate
import works.merc.keryx.app.data.local.FtsManager
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.createSchemaV2
import works.merc.keryx.app.fileDb
import works.merc.keryx.app.platform.BodyFiles
import works.merc.keryx.app.platform.Gzip
import works.merc.keryx.app.platform.StoredBody
import works.merc.keryx.app.platform.TransportConnections
import works.merc.keryx.app.platform.TransportFiles
import works.merc.keryx.app.platform.TransportOpenMode
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.time.Duration.Companion.minutes
import kotlin.random.Random
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * A hand-rolled [CloudStorage] over an in-memory map of basenames, modelling what the delta sync has
 * to tolerate from real providers: an eventually consistent listing (a new file is missing from the
 * next [listingDelay] listings, a deleted one keeps being listed for [ghostListings] more),
 * duplicate names in a listing ([duplicateNames], as Google Drive can return), a 404 for a missing
 * file, a create-only write that refuses an existing name, and a revision-checked replace. One-shot
 * queued results let a test force any failure. The server's own clock ([serverClock]) stamps every
 * write, and a listing reports each file's age by it ([CloudFileEntry.serverAgeMillis]) and the stamp itself
 * ([CloudFileEntry.serverModifiedMillis]).
 *
 * With [reservesCreates] it also reserves a create's identity as Google Drive does (a pre-generated file id,
 * [reserveCreate]): a create under a reservation stores the file with that id, and [metadataListed] of an entry whose rev
 * is a reservation answers from the file with that id — `null` until one exists — never from the name. A reservation a
 * file was created under stays in use once that file is gone ([usedReservations]): a create under it gets a 409, and
 * [createReserved] answers [ReservedCreate.ReservationUsed]. [queueCreateDelayed] holds a create back, as a server still
 * holding a request the client gave up on, until [landDelayedCreates].
 */
internal class FakeCloudStorage : CloudStorage {
    class StoredFile(val bytes: ByteArray, val rev: String, val visibleFromListing: Long, val modifiedAt: Long = 0L, val id: String? = null)

    /**
     * The server's clock (Unix millis), independent of any device's: it stamps every write, and a
     * listing reports each file's age as its current value minus the file's stamp, and the stamp itself.
     */
    var serverClock: () -> Long = { 0L }

    val files = linkedMapOf<String, StoredFile>()
    private val ghosts = mutableMapOf<String, Pair<StoredFile, Long>>()
    private var revCounter = 0

    var listings = 0L
        private set

    /** How many listings right after a write still miss the new file (0: the next listing shows it). */
    var listingDelay: () -> Long = { 0L }

    /** Further listings a deleted file is still listed for. */
    var ghostListings: () -> Long = { 0L }

    /** When true, every listed file is listed twice. */
    var duplicateNames = false

    var metadataCount = 0
    var pointerChecks = 0
    var downloadCount = 0
    var createCount = 0
    var uploadCount = 0
    var deleteCount = 0
    var listCount = 0
    var downloadedBytes = 0L
    var uploadedBytes = 0L

    /** Every name written, in order. */
    val written = mutableListOf<String>()

    /** Runs at the start of every [metadata] call. */
    var metadataHook: (suspend (String) -> Unit)? = null

    /** When set, [download] suspends on it first. */
    var downloadGate: CompletableDeferred<Unit>? = null

    /** Runs at the start of every [download] call, with the basename. */
    var downloadHook: (suspend (String) -> Unit)? = null

    private val metadataQueue = ArrayDeque<Result<CloudFileMeta?>>()
    private val downloadQueue = ArrayDeque<Result<CloudFileMeta>>()
    private val createQueue = ArrayDeque<Result<CloudFileMeta>>()
    private val uploadQueue = ArrayDeque<Result<CloudFileMeta>>()
    private val listQueue = ArrayDeque<Result<List<CloudFileEntry>>>()
    private val deleteQueue = ArrayDeque<Result<Unit>>()

    fun queueMetadata(r: Result<CloudFileMeta?>) = metadataQueue.addLast(r)
    fun queueDownload(r: Result<CloudFileMeta>) = downloadQueue.addLast(r)
    fun queueCreate(r: Result<CloudFileMeta>) = createQueue.addLast(r)
    fun queueUpload(r: Result<CloudFileMeta>) = uploadQueue.addLast(r)
    fun queueList(r: Result<List<CloudFileEntry>>) = listQueue.addLast(r)
    fun queueDelete(r: Result<Unit>) = deleteQueue.addLast(r)

    fun clearQueues() {
        metadataQueue.clear(); metadataListedQueue.clear(); downloadQueue.clear(); createQueue.clear(); uploadQueue.clear(); listQueue.clear(); deleteQueue.clear()
        createLostResponseQueue.clear(); createNamedQueue.clear(); reserveQueue.clear(); createReservedQueue.clear()
    }

    /** When true, [reserveCreate] reserves an id, as Google Drive's `files.generateIds` does; otherwise it returns `null`. */
    var reservesCreates = false

    /** Every reservation [reserveCreate] handed out, in order. */
    val reservations = mutableListOf<String>()
    private var reservationCounter = 0

    /** Every reservation a file was created under, including the files deleted since. */
    val usedReservations = mutableSetOf<String>()

    private val reserveQueue = ArrayDeque<Result<String?>>()
    private val createReservedQueue = ArrayDeque<Result<ReservedCreate>>()
    private val delayedCreateNames = mutableSetOf<String>()
    private val delayedCreates = mutableListOf<() -> String?>()

    var createReservedCount = 0

    /** Runs at the start of every [createReserved] call, before anything else. */
    var createReservedHook: (suspend () -> Unit)? = null

    /** A one-shot result for the next [createReserved], answered before anything is stored. */
    fun queueCreateReserved(r: Result<ReservedCreate>) = createReservedQueue.addLast(r)

    /**
     * The next [create] of [name] fails as if its response were lost, without being carried out: the server holds it
     * until [landDelayedCreates] — under its reservation, unless that is in use by then (a 409, nothing created).
     */
    fun queueCreateDelayed(name: String) {
        delayedCreateNames += base(name)
    }

    /** Carries out every create [queueCreateDelayed] held back, in order; returns the names created. */
    fun landDelayedCreates(): List<String> {
        val pending = delayedCreates.toList()
        delayedCreates.clear()
        return pending.mapNotNull { it() }
    }
    private val createLostResponseQueue = mutableMapOf<String, ArrayDeque<Result<CloudFileMeta>>>()
    private val createNamedQueue = mutableMapOf<String, ArrayDeque<Result<CloudFileMeta>>>()

    /**
     * A one-shot result for the next [reserveCreate] (a failed reservation, say). A queued reservation (`Ok` with an id)
     * is registered like one [reserveCreate] makes, so a create or lookup under it behaves the same.
     */
    fun queueReserve(r: Result<String?>) = reserveQueue.addLast(r)

    /**
     * The next [create] of [name] is carried out as usual but answers [r] instead of its own result: the server created
     * the file and the response was lost (a dropped connection, a cancellation).
     */
    fun queueCreateLostResponse(name: String, r: Result<CloudFileMeta>) =
        createLostResponseQueue.getOrPut(base(name)) { ArrayDeque() }.addLast(r)

    /** A one-shot result for the next [create] of [name], answered before anything is stored ([queueCreate] for one name). */
    fun queueCreateOf(name: String, r: Result<CloudFileMeta>) =
        createNamedQueue.getOrPut(base(name)) { ArrayDeque() }.addLast(r)

    override suspend fun reserveCreate(path: String): Result<String?> {
        reserveQueue.removeFirstOrNull()?.let { queued ->
            if (queued is Result.Ok) queued.value?.let { reservations += it }
            return queued
        }
        if (!reservesCreates) return Result.Ok(null)
        val id = "reserved-${++reservationCounter}"
        reservations += id
        return Result.Ok(id)
    }

    private fun base(path: String) = path.substringAfterLast('/')

    /** Stores [bytes] as [name], visible to the next listing. */
    fun put(name: String, bytes: ByteArray, rev: String = "seeded-${++revCounter}") {
        files[base(name)] = StoredFile(bytes, rev, listings, serverClock())
    }

    fun bytesOf(name: String): ByteArray? = files[base(name)]?.bytes

    fun names(): Set<String> = files.keys.toSet()

    fun transportNames(): List<TransportFileName> = files.keys.mapNotNull(TransportFileName::parse)

    override suspend fun authenticate(): Result<Unit> = Result.Ok(Unit)

    override suspend fun metadata(path: String): Result<CloudFileMeta?> {
        metadataCount++
        if (path == SYNC_POINTER_PATH) pointerChecks++
        metadataHook?.invoke(path)
        metadataQueue.removeFirstOrNull()?.let { return it }
        return Result.Ok(files[base(path)]?.let { CloudFileMeta(it.rev) })
    }

    var metadataListedCount = 0

    private val metadataListedQueue = ArrayDeque<Result<CloudFileMeta?>>()

    /** A one-shot result for the next [metadataListed] (a failed lookup by id, say). */
    fun queueMetadataListed(r: Result<CloudFileMeta?>) = metadataListedQueue.addLast(r)

    /** Runs at the start of every [metadataListed] call, with the entry (it may [queueMetadataListed] that call's answer). */
    var metadataListedHook: (suspend (CloudFileEntry) -> Unit)? = null

    /**
     * The file itself, as a provider addressing it by what the entry's rev carries answers (Google Drive by id): never
     * from [queueMetadata]'s queue, which stands for the name lookup's listing lag, and never hooked by [metadataHook];
     * [queueMetadataListed] (or [metadataListedHook]) forces its own answers.
     */
    override suspend fun metadataListed(entry: CloudFileEntry): Result<CloudFileMeta?> {
        metadataListedCount++
        metadataListedHook?.invoke(entry)
        metadataListedQueue.removeFirstOrNull()?.let { return it }
        if (entry.rev in reservations) {
            return Result.Ok(files[entry.name]?.takeIf { it.id == entry.rev }?.let { CloudFileMeta(it.rev) })
        }
        return Result.Ok(files[entry.name]?.let { CloudFileMeta(it.rev) })
    }

    override suspend fun download(path: String, destPath: String): Result<CloudFileMeta> {
        downloadCount++
        downloadGate?.await()
        downloadHook?.invoke(base(path))
        downloadQueue.removeFirstOrNull()?.let { return it }
        val f = files[base(path)] ?: return Result.Err(CloudStorageException("HTTP 404: not found: $path"))
        downloadedBytes += f.bytes.size
        File(destPath).writeBytes(f.bytes)
        return Result.Ok(CloudFileMeta(f.rev))
    }

    private fun store(path: String, data: ByteArray, id: String? = files[base(path)]?.id): CloudFileMeta {
        val rev = "r${++revCounter}"
        // list() counts itself before filtering, so the next listing is number listings + 1.
        files[base(path)] = StoredFile(data, rev, listings + listingDelay() + 1, serverClock(), id)
        if (id != null && id in reservations) usedReservations += id
        ghosts.remove(base(path))
        uploadedBytes += data.size
        written += base(path)
        return CloudFileMeta(rev)
    }

    /**
     * When true, a revision-checked [upload] to a name with no file creates it instead of conflicting — what OneDrive
     * might do, since it does not document refusing it ("OneDrive: a revision-checked upload to a removed file is
     * undocumented" in `docs/known-issues.md`).
     */
    var revisionCheckedUploadCreatesMissing = false

    /**
     * When true, the next revision-checked [upload] writes without checking, then this goes back to false: Google
     * Drive's check passed before another device's write landed, so this write overwrites it unnoticed ("Google Drive:
     * an upload can overwrite another device's upload unnoticed" in `docs/known-issues.md`).
     */
    var skipNextRevisionCheck = false

    override suspend fun upload(path: String, sourcePath: String, expectedRev: String?): Result<CloudFileMeta> {
        val data = File(sourcePath).readBytes()
        uploadCount++
        uploadQueue.removeFirstOrNull()?.let { return it }
        val current = files[base(path)]
        if (expectedRev != null && skipNextRevisionCheck) {
            skipNextRevisionCheck = false
            return Result.Ok(store(path, data))
        }
        if (expectedRev != null && current == null && revisionCheckedUploadCreatesMissing) return Result.Ok(store(path, data))
        if (expectedRev != null && current?.rev != expectedRev) return Result.Err(SyncConflictException())
        return Result.Ok(store(path, data))
    }

    /** Runs in every [create] once the source has been read, with the cloud path and the local source path. */
    var createHook: (suspend (path: String, sourcePath: String) -> Unit)? = null

    override suspend fun create(path: String, sourcePath: String, reserved: String?): Result<CloudFileMeta> {
        val data = File(sourcePath).readBytes()
        createHook?.invoke(path, sourcePath)
        createCount++
        createQueue.removeFirstOrNull()?.let { return it }
        createNamedQueue[base(path)]?.removeFirstOrNull()?.let { return it }
        if (reserved != null) {
            require(reserved in reservations) { "Not a reservation of this storage: $reserved" }
            if (reserved in usedReservations) return Result.Err(CloudStorageException("HTTP 409: reservation already in use"))
        }
        if (files.containsKey(base(path))) return Result.Err(SyncConflictException())
        if (delayedCreateNames.remove(base(path))) {
            delayedCreates += {
                if (reserved != null && reserved in usedReservations) {
                    null
                } else {
                    check(!files.containsKey(base(path))) { "A delayed create landing on an existing name is not modelled: $path" }
                    store(path, data, id = reserved)
                    base(path)
                }
            }
            return Result.Err(CloudStorageException("simulated lost response (the server still holds the create)"))
        }
        val stored = store(path, data, id = reserved)
        createLostResponseQueue[base(path)]?.removeFirstOrNull()?.let { return it }
        return Result.Ok(stored)
    }

    /**
     * The create sent again under [reserved], with no name check: [ReservedCreate.ReservationUsed] when a file was ever
     * created under it; a [SyncConflictException] when a file of the name is in place under another identity — the race
     * resolution keeping that one, as Google Drive keeps the lower id, so this request's file is created and deleted
     * again, its reservation used; otherwise the file is created under it.
     */
    override suspend fun createReserved(path: String, sourcePath: String, reserved: String): Result<ReservedCreate> {
        val data = File(sourcePath).readBytes()
        createReservedCount++
        createReservedHook?.invoke()
        createReservedQueue.removeFirstOrNull()?.let { return it }
        require(reserved in reservations) { "Not a reservation of this storage: $reserved" }
        if (reserved in usedReservations) return Result.Ok(ReservedCreate.ReservationUsed)
        if (files.containsKey(base(path))) {
            usedReservations += reserved
            return Result.Err(SyncConflictException())
        }
        return Result.Ok(ReservedCreate.Created(store(path, data, id = reserved)))
    }

    /** The names [delete] removed, in order. */
    val deleted = mutableListOf<String>()

    override suspend fun delete(path: String): Result<Unit> {
        deleteCount++
        deleteQueue.removeFirstOrNull()?.let { return it }
        files.remove(base(path))?.let {
            ghosts[base(path)] = it to listings + ghostListings()
            deleted += base(path)
        }
        return Result.Ok(Unit)
    }

    /** The revision each [rename] was told the caller had read. */
    val renamedRevs = mutableListOf<String>()

    override suspend fun rename(from: String, to: String, rev: String): Result<Unit> {
        renamedRevs += rev
        if (files[base(from)]?.let { it.rev != rev } == true) return Result.Err(SyncConflictException())
        val f = files.remove(base(from)) ?: return Result.Ok(Unit)
        if (files.containsKey(base(to))) {
            files[base(from)] = f
            return Result.Err(CloudStorageException("destination exists: $to"))
        }
        files[base(to)] = f
        return Result.Ok(Unit)
    }

    /** Runs at the start of every [list] call. */
    var listHook: (suspend () -> Unit)? = null

    /** Names every [list] leaves out while it is true for them, as a listing lagging behind a write would. */
    var listingHides: (String) -> Boolean = { false }

    /** What [serverNow] answers instead of [serverClock]'s time, once set. */
    var serverNowAnswer: (() -> Result<Long?>)? = null

    override suspend fun serverNow(): Result<Long?> = serverNowAnswer?.invoke() ?: Result.Ok(serverClock())

    override suspend fun list(prefix: String): Result<List<CloudFileEntry>> {
        listHook?.invoke()
        listCount++
        listings++
        listQueue.removeFirstOrNull()?.let { return it }
        val serverNow = serverClock()
        fun entry(name: String, f: StoredFile) = CloudFileEntry(name, f.rev, f.bytes.size.toLong(), serverNow - f.modifiedAt, f.modifiedAt)
        val visible = files.filter { (_, f) -> f.visibleFromListing <= listings }.map { (name, f) -> entry(name, f) }
        val ghostEntries = ghosts.filter { (_, g) -> g.second >= listings }.map { (name, g) -> entry(name, g.first) }
        ghosts.entries.removeAll { it.value.second < listings }
        val all = (visible + ghostEntries).filter { it.name.startsWith(prefix) && !listingHides(it.name) }
        return Result.Ok(if (duplicateNames) all.flatMap { listOf(it, it.copy(rev = it.rev + "-dup")) } else all)
    }
}

/** [SyncRepository.syncForAllTexts] over the connection there is now. */
internal suspend fun SyncRepository.syncForAllTexts(): Result<Unit> = syncForAllTexts(completedReceives.value.connection)

/** Deterministic lowercase-UUID ids for generations and devices. */
@OptIn(ExperimentalUuidApi::class)
internal fun idSource(random: Random): () -> String = { Uuid.fromByteArray(random.nextBytes(16)).toString() }

/**
 * One device of a sync test: its own file database, search index, temp and data directories, and a
 * [SyncRepository] over the shared [cloud]. [restart] replaces the repository as a process restart
 * would, keeping the database and the data directory.
 */
internal class SyncDevice(
    val label: String,
    val cloud: CloudStorage,
    private val clock: Clock,
    private val scope: CoroutineScope,
    private val newId: () -> String,
    val notificationCenter: NotificationCenter = NotificationCenter(),
    private val compactionAllowed: () -> Boolean = { true },
    private val automaticSyncScopeFlow: () -> Flow<AutoSyncScope> = { flowOf(AutoSyncScope.FULL) },
    existingDbFile: File? = null,
    private val publishIdRemaps: suspend () -> Unit = {},
) : AutoCloseable {
    val file: File
    val driver: SqlDriver
    val db: KeryxDatabase
    val fts: FtsManager
    val tempDir: File = Files.createTempDirectory("keryx-sync-$label-tmp").toFile()
    val dataDir: File = Files.createTempDirectory("keryx-sync-$label-data").toFile()
    var repo: SyncRepository
        private set
    var activityCenter = ActivityCenter()
        private set

    /** Whether a cloud provider is connected; the state it leaves behind is the test's to clear. */
    @Volatile
    var connected = true

    /** What the connected provider is instead of [cloud], once set. */
    @Volatile
    var cloudOverride: (() -> CloudStorage?)? = null

    /** The size this device splits its sends at instead of the usual one, once set; kept over [restart]. */
    var sendLimits: SendLimits? = null
        set(value) {
            field = value
            repo.sendLimits = value ?: SendLimits()
        }

    /** Runs between two transactions of this device's search indexing. */
    var betweenIndexBatches: suspend () -> Unit = {}

    /** When this device folds: at any uncovered delta unless set; kept over [restart]. */
    var foldLimits: FoldLimits = FoldLimits(due = 1)
        set(value) {
            field = value
            repo.foldLimits = value
        }

    /**
     * Whether a failed sync of this device is tried again by itself; kept over [restart]. Off unless set: the wait passes in
     * real time in a long simulation, and in virtual time while a test waits for real I/O, so a sync no test asked for could
     * run at any point — even one of a "process" [restart] ended.
     */
    var retriesFailedSyncs = false
        set(value) {
            field = value
            repo.retryDelayMs = retryDelay()
        }

    private fun retryDelay(): (Int) -> Long = if (retriesFailedSyncs) ::syncRetryDelayMs else { _ -> Long.MAX_VALUE }

    init {
        if (existingDbFile == null) {
            val (f, d, database) = fileDb()
            file = f; driver = d; db = database
        } else {
            file = existingDbFile
            driver = works.merc.keryx.app.data.local.ImmediateTransactionSqliteDriver(
                "jdbc:sqlite:${existingDbFile.absolutePath}",
                works.merc.keryx.app.data.local.sqliteConnectionProperties().apply { remove("foreign_keys") },
            )
            db = KeryxDatabase(driver)
        }
        fts = FtsManager(driver, beforePendingWrite = {}, toPlainText = HtmlText::toPlainText, betweenIndexBatches = { betweenIndexBatches() })
        runBlocking { fts.ensureIndexed() }
        repo = newRepo()
    }

    private fun newRepo(): SyncRepository {
        activityCenter = ActivityCenter()
        return SyncRepository(
            driver = driver,
            db = db,
            ftsManager = fts,
            cloudProvider = { cloudOverride.let { if (it != null) it() else cloud.takeIf { connected } } },
            clock = clock,
            scope = scope,
            activityCenter = activityCenter,
            notificationCenter = notificationCenter,
            localDbPath = file.absolutePath,
            tempDir = tempDir.absolutePath,
            dataDir = dataDir.absolutePath,
            automaticSyncScopeFlow = automaticSyncScopeFlow,
            compactionAllowedFlow = { flowOf(compactionAllowed()) },
            newId = newId,
            publishIdRemaps = publishIdRemaps,
        ).also { repo ->
            sendLimits?.let { repo.sendLimits = it }
            repo.foldLimits = foldLimits
            repo.retryDelayMs = retryDelay()
        }
    }

    /** A new [SyncRepository] over the same database, as after the process restarted. */
    fun restart() {
        repo = newRepo()
    }

    fun state(key: String): String? = db.sync_stateQueries.get(key).executeAsOneOrNull()

    /**
     * The pointer revision this device holds as known for its generation, read the way `DeltaSync` reads it: this
     * build's record (`<format>|<generation>|<rev>`) while it names the generation and the earlier builds' key agrees
     * with it (the revision for a format-3 pointer, absent otherwise), else what that key holds.
     */
    fun pointerRev(): String? {
        val earlier = state(SYNC_STATE_KS_POINTER_REV_EARLIER)
        val parts = state(SYNC_STATE_KS_POINTER)?.split('|', limit = 3)
        val own = parts?.takeIf { it.size == 3 && it[1] == state(SYNC_STATE_KS_GENERATION) }
        val ownRev = own?.get(2)?.takeIf { it.isNotEmpty() }
        val ownFormat = own?.get(0)?.toLongOrNull()
        return when {
            ownRev != null && ownFormat != null && earlier == ownRev.takeIf { ownFormat < 4 } -> ownRev
            else -> earlier
        }
    }

    /** The transport format this device's record gives its generation, `null` when it holds none for it. */
    fun pointerRecordFormat(): Long? =
        state(SYNC_STATE_KS_POINTER)?.split('|', limit = 3)?.takeIf { it.size == 3 && it[1] == state(SYNC_STATE_KS_GENERATION) }?.get(0)?.toLongOrNull()

    fun outbox() = db.sync_bookkeepingQueries.outboxAll().executeAsList()

    fun capture() = db.sync_bookkeepingQueries.captureState().executeAsOne()

    /** Every feed's raw folder assignment (`ks_feed_folder_raw`), as `feed_id|folder_updated_at|folder_id`. */
    fun rawFolders(): List<String> = db.sync_bookkeepingQueries.feedFolderRawAll().executeAsList()
        .map { "${it.feed_id}|${it.folder_updated_at ?: ""}|${it.folder_id ?: ""}" }

    override fun close() {
        driver.close()
        tempDir.deleteRecursively()
        dataDir.deleteRecursively()
        file.delete()
    }
}

/** Builders for cloud files a test plants directly. */
internal object SyncFiles {
    fun sha256Hex(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    fun gzip(plain: File): ByteArray {
        val gz = File.createTempFile("keryx-gz-", ".gz")
        try {
            Gzip.compressFile(plain.absolutePath, gz.absolutePath)
            return gz.readBytes()
        } finally {
            gz.delete()
        }
    }

    fun gunzip(bytes: ByteArray): File {
        val gz = File.createTempFile("keryx-gunzip-", ".gz").apply { writeBytes(bytes) }
        val plain = File.createTempFile("keryx-gunzip-", ".db")
        Gzip.decompressFile(gz.absolutePath, plain.absolutePath, MAX_SYNC_DB_SIZE_BYTES)
        gz.delete()
        return plain
    }

    /**
     * A transport file for [meta] with [statements] run on it (rows, a different `user_version`, …),
     * named by the hash of its final content. Returns the name and the gzip bytes.
     */
    fun transportFile(meta: TransportMeta, vararg statements: String): Pair<TransportFileName, ByteArray> {
        val plain = File.createTempFile("keryx-planted-", ".db")
        try {
            TransportFiles.createEmpty(plain.absolutePath, meta)
            TransportConnections.open(plain.absolutePath, TransportOpenMode.READ_WRITE).use { c -> statements.forEach(c::exec) }
            TransportFixtures.nameBodies(plain.absolutePath)
            // A delta's and a base's name may carry the 12 digits an earlier build wrote.
            val hash = sha256Hex(plain)
            val name = meta.fileName(if (meta.kind == TransportFileKind.SEGMENT) hash else hash.take(12))
            return name to gzip(plain)
        } finally {
            plain.delete()
        }
    }

    /** Rows of [sql] on the transport file in [gzBytes]. */
    fun query(gzBytes: ByteArray, sql: String): List<List<String?>> {
        val plain = gunzip(gzBytes)
        try {
            return TransportConnections.open(plain.absolutePath, TransportOpenMode.READ_ONLY).use { it.queryRows(sql) }
        } finally {
            plain.delete()
        }
    }
}

/** Builders for the pre-delta `keryx.db.gz` and its stub. */
internal object PreDeltaFiles {
    /** A feed row of the version-2 schema. */
    fun feed(id: String, updatedAt: Long = 1) =
        "INSERT INTO feeds (id, url, title, updated_at, created_at, sort_order) VALUES ('$id', 'https://legacy/$id', '$id', $updatedAt, 1, 0)"

    /** An article row of the version-2 schema (its feed must be in the same file). */
    fun article(id: String, feedId: String, body: String = "legacy body $id", read: Boolean = false, readAt: Long? = null) =
        "INSERT INTO articles (id, feed_id, guid, url, title, content, is_read, read_at, cached_at, search_text, updated_at, created_at) " +
            "VALUES ('$id', '$feedId', 'g-$id', 'https://legacy/$id', 'Title $id', '<p>$body</p>', ${if (read) 1 else 0}, ${readAt ?: "NULL"}, 1, '', 1, 1)"

    /**
     * A pre-delta database of [userVersion] (the version-2 schema — what the last pre-delta builds
     * wrote) with [statements] run on it, gzip-compressed.
     */
    fun database(vararg statements: String, userVersion: Long = 2): ByteArray {
        val plain = File.createTempFile("keryx-predelta-", ".db")
        try {
            val driver = app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver("jdbc:sqlite:${plain.absolutePath}", java.util.Properties())
            try {
                driver.createSchemaV2()
                statements.forEach { driver.execute(null, it, 0) }
                if (userVersion != 2L) driver.execute(null, "PRAGMA user_version = $userVersion", 0)
            } finally {
                driver.close()
            }
            return SyncFiles.gzip(plain)
        } finally {
            plain.delete()
        }
    }

    /** The stub, gzip-compressed, as this version writes it. */
    fun stub(): ByteArray {
        val plain = File.createTempFile("keryx-stub-", ".db")
        try {
            TransportFiles.createLegacyStub(plain.absolutePath)
            return SyncFiles.gzip(plain)
        } finally {
            plain.delete()
        }
    }

    /** Whether [gzBytes] is the stub. */
    fun isStub(gzBytes: ByteArray?): Boolean {
        val plain = SyncFiles.gunzip(gzBytes ?: return false)
        try {
            return TransportFiles.isLegacyStub(plain.absolutePath)
        } finally {
            plain.delete()
        }
    }

    /** The cloud's `.bak` archives of the pre-delta file. */
    fun backups(cloud: FakeCloudStorage): List<String> = cloud.names().filter { it.startsWith("keryx-") && it.endsWith(".db.gz.bak") }
}

/** Thrown by a test hook to stand in for the process dying at that point. */
internal class SimulatedCrash : RuntimeException("simulated crash")

/** The pre-delta file's name as [FakeCloudStorage] keys it (a basename, no leading slash). */
internal val CLOUD_DB_GZ_NAME = CLOUD_DB_GZ_PATH.removePrefix("/")

/**
 * File-database sync scenarios: room for a slow CI runner (creating SQLite files takes close to a
 * minute on a Windows runner), past `runTest`'s default one-minute timeout, which is meant to catch a hang.
 */
internal fun slowTest(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = 5.minutes, testBody = body)

internal fun KeryxDatabase.hasFeed(id: String) = feedsQueries.getById(id).executeAsOneOrNull()?.let { it.deleted_at == null } == true

/** The generation [cloud]'s pointer names. */
internal fun generationOf(cloud: FakeCloudStorage): String =
    (SyncPointer.parse(cloud.bytesOf(SYNC_POINTER_PATH)!!.decodeToString()) as Result.Ok).value.generation

/** SQL that inserts a minimal feed row, for planting rows in a transport file. */
internal fun feedRow(id: String) =
    "INSERT INTO feeds (id, url, title, updated_at, created_at, sort_order) VALUES ('$id', 'https://$id', '$id', 1, 1, 0)"

internal val METERED = NetworkCondition(metered = true, dataSaver = false)
internal val METERED_DATA_SAVER = NetworkCondition(metered = true, dataSaver = true)

/** The network a gated device sees, and its "Automatic sync over mobile data" setting. */
internal class Net(initial: NetworkCondition = NetworkCondition.UNRESTRICTED, mode: MeteredSyncMode = MeteredSyncMode.DELTAS_ONLY) {
    val monitor = FakeNetworkConditionMonitor(initial)
    val mode = MutableStateFlow(mode)
    val flow: () -> Flow<AutoSyncScope> = { NetworkUsagePolicy.automaticSyncScopeFlow(monitor.condition, this.mode) }

    fun set(condition: NetworkCondition) {
        monitor.current.value = condition
    }
}

/** The time stamped on transport files a test plants (the clock a test syncs by is its own). */
internal const val PLANTED_FILE_TIME_MS = 1_700_000_000_000L

/** Plants a base of [device] in [generation] whose vector is [vector] and whose rows are [statements]. */
internal fun FakeCloudStorage.plantBase(
    generation: String,
    device: String,
    vector: Map<String, Long>,
    vararg statements: String,
): TransportFileName {
    val vectorRows = vector.map { (d, seq) -> "INSERT INTO ks_vector (device, seq) VALUES ('$d', $seq)" }
    val (name, bytes) = SyncFiles.transportFile(
        TransportMeta(generation, TransportFileKind.BASE, device, 1, PLANTED_FILE_TIME_MS),
        *(vectorRows + statements).toTypedArray(),
    )
    put(name.fileName, bytes)
    return name
}

internal fun FakeCloudStorage.plantDelta(generation: String, device: String, seq: Long, vararg statements: String): TransportFileName {
    val (name, bytes) = SyncFiles.transportFile(TransportMeta(generation, TransportFileKind.DELTA, device, seq, PLANTED_FILE_TIME_MS), *statements)
    put(name.fileName, bytes)
    return name
}

/** A segment of [device] in [generation] holding [statements], not planted: its name and bytes. */
internal fun segmentFile(generation: String, device: String, number: Long, vararg statements: String): Pair<TransportFileName, ByteArray> =
    SyncFiles.transportFile(TransportMeta(generation, TransportFileKind.SEGMENT, device, number, PLANTED_FILE_TIME_MS), *statements)

/** The coverage of the base file [name] as stored in [cloud]. */
internal fun coverageOf(cloud: FakeCloudStorage, name: TransportFileName): BaseCoverage {
    val plain = SyncFiles.gunzip(checkNotNull(cloud.bytesOf(name.fileName)) { "no ${name.fileName}" })
    try {
        return TransportFiles.readCoverage(plain.absolutePath, name)
    } finally {
        plain.delete()
    }
}

/** The `ks_part` row by which a base names [segment]. */
internal fun partRow(segment: Pair<TransportFileName, ByteArray>): String =
    "INSERT INTO ks_part (name, size, rows) VALUES ('${segment.first.fileName}', ${segment.second.size}, 1)"

/** Plants a body file (of schema [version]) holding [bodies], each whole or only its pieces in the given range, and returns its name. */
internal fun FakeCloudStorage.plantBodies(
    createdAt: Long,
    vararg bodies: Pair<StoredBody, LongRange?>,
    version: Long = BodyFileSchema.VERSION,
): BodyFileName {
    val plain = File.createTempFile("keryx-planted-", ".db")
    try {
        BodyFiles.createEmpty(plain.absolutePath, createdAt)
        for ((body, pieces) in bodies) {
            if (pieces == null) BodyFiles.add(plain.absolutePath, body) else BodyFiles.add(plain.absolutePath, body, pieces.first, pieces.last + 1)
        }
        TransportConnections.open(plain.absolutePath, TransportOpenMode.READ_WRITE).use { it.exec("PRAGMA user_version = $version") }
        val name = BodyFileName(createdAt, BodyFiles.pieces(plain.absolutePath).size, SyncFiles.sha256Hex(plain).take(TRANSPORT_HASH_HEX_DIGITS))
        put(name.fileName, SyncFiles.gzip(plain))
        return name
    } finally {
        plain.delete()
    }
}

/** The body [text] makes. */
internal fun storedBody(text: String, kind: Long = ArticleBody.KIND_CONTENT): StoredBody =
    text.encodeToByteArray().let { StoredBody(ArticleBody.hashOf(kind, it), kind, it) }

/**
 * Gives this device an article of [feedId], [id], whose body goes into a body file and is changed again each time one has
 * been uploaded, so that no sync gets to send it before what is returned is called.
 */
internal fun SyncDevice.keepChangingABody(feedId: String, id: String = "changing"): () -> Unit {
    sendLimits = SendLimits(packed = 120_000, unpacked = 300_000, inlineBody = 5_000)
    fun text(n: Int) = "body $n ".repeat(2_000)
    driver.execute(null, TransportFixtures.article(id, feedId, content = text(0)), 0)
    val hook = repo.testHook
    var changing = true
    var edits = 0
    repo.testHook = { point, name ->
        hook?.invoke(point, name)
        if (changing && point == SyncHookPoint.AFTER_BODY_UPLOAD) {
            edits++
            val hash = storedBody(text(edits)).hash
            driver.execute(
                null,
                "UPDATE articles SET content = '${text(edits)}', body_hash = '$hash', held_body_hash = '$hash', " +
                    "body_updated_at = ${1_000 + edits} WHERE id = '$id'",
                0,
            )
        }
    }
    return { changing = false }
}

/** The `body_locations` row saying [pack] has piece [seq] of the [count] of [body]. */
internal fun placeRow(body: StoredBody, pack: BodyFileName, seq: Long = 0, count: Long = 1): String =
    "INSERT INTO body_locations (hash, seq, count, pack) VALUES ('${body.hash}', $seq, $count, '${pack.fileName}')"

/** [inner] whose listings leave out the transport files [hidden] accepts, as a lagging listing would. */
internal class MissingListing(
    private val inner: FakeCloudStorage,
    private val byNameToo: Boolean = false,
    private val hidden: (String) -> Boolean,
) : CloudStorage by inner {
    override suspend fun metadata(path: String): Result<CloudFileMeta?> =
        if (byNameToo && hidden(path.removePrefix("/"))) Result.Ok(null) else inner.metadata(path)

    /** Through its own revision a file is found all the same, but no other copy of its name. */
    override suspend fun metadataListed(entry: CloudFileEntry): Result<CloudFileMeta?> =
        if (hidden(entry.name) && inner.files[entry.name]?.rev != entry.rev) Result.Ok(null) else inner.metadataListed(entry)

    override suspend fun list(prefix: String): Result<List<CloudFileEntry>> = when (val r = inner.list(prefix)) {
        is Result.Ok -> Result.Ok(r.value.filterNot { (TransportFileName.parseAny(it.name) ?: BodyFileName.parse(it.name)) != null && hidden(it.name) })
        is Result.Err -> r
    }
}
