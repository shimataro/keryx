package works.merc.keryx.app.domain

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.data.cloud.GoogleDriveStorage
import works.merc.keryx.app.data.cloud.DriveEmulator
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.CLOUD_DB_GZ_PATH
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudBackupForm
import works.merc.keryx.app.core.CloudDataIncompatibleException
import works.merc.keryx.app.core.CloudDownloadTooLargeException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_MAX_RETRY
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_GENERATION
import works.merc.keryx.app.core.SYNC_STATE_KS_LEGACY_STUB_REV
import works.merc.keryx.app.core.SchemaVersionException
import works.merc.keryx.app.core.cloudBackupForm
import works.merc.keryx.app.core.cloudBackupPath
import works.merc.keryx.app.core.SyncFileNames
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.data.cloud.cloudFileName
import works.merc.keryx.app.data.cloud.CloudFileMeta
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.fileDb
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.insertFolder
import works.merc.keryx.app.insertTag
import works.merc.keryx.app.platform.DatabaseMerger
import java.io.File
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** Thrown by a test hook to stand in for the process dying at that point. */
/**
 * "Migration from the Pre-Delta Format" and the legacy watch (`docs/sync-architecture.md`) end to end
 * against [FakeCloudStorage]: a cloud that still holds only `keryx.db.gz`, devices racing on the
 * pointer and the stub, an older build writing in between, a crash after every step, and the stub an
 * older build must refuse.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LegacyMigrationTest {

    private val devices = mutableListOf<SyncDevice>()
    private var now = 1_700_000_000_000L
    private val clock = Clock { now }
    private val ids = idSource(Random(7))

    @AfterTest
    fun tearDown() {
        devices.forEach { it.close() }
    }

    private fun TestScope.device(label: String, cloud: FakeCloudStorage): SyncDevice =
        SyncDevice(label, cloud, clock, backgroundScope, ids).also(devices::add)

    private suspend fun SyncDevice.syncOk() {
        val result = repo.sync()
        assertIs<Result.Ok<Unit>>(result, "$label: $result")
    }

    private fun SyncDevice.rows(sql: String): List<List<String?>> = driver.executeQuery(null, sql, { c ->
        QueryResult.Value(buildList { while (c.next().value) add((0 until 3).map { i -> runCatching { c.getString(i) }.getOrNull() }) })
    }, 0).value

    private fun transportFeeds(cloud: FakeCloudStorage, name: TransportFileName): Set<String> =
        SyncFiles.query(cloud.bytesOf(name.fileName)!!, "SELECT id FROM feeds").map { it[0]!! }.toSet()

    /** A pre-delta cloud: one feed with an article, a folder, a tag on the feed, a global setting. */
    private fun legacyCloud(): Pair<FakeCloudStorage, ByteArray> {
        val cloud = FakeCloudStorage()
        val bytes = PreDeltaFiles.database(
            "INSERT INTO folders (id, name, sort_order, updated_at, created_at) VALUES ('lfolder', 'Legacy folder', 0, 1, 1)",
            PreDeltaFiles.feed("lf1"),
            "UPDATE feeds SET folder_id = 'lfolder', folder_updated_at = 2 WHERE id = 'lf1'",
            PreDeltaFiles.article("la1", "lf1", body = "ancient wisdom", read = true, readAt = 5),
            "INSERT INTO tags (id, name, sort_order, updated_at, created_at) VALUES ('ltag', 'Legacy tag', 0, 1, 1)",
            "INSERT INTO feed_tags (feed_id, tag_id, updated_at) VALUES ('lf1', 'ltag', 1)",
            "INSERT INTO global_settings (key, value, updated_at) VALUES ('read_timeout_seconds', '45', 3)",
        )
        cloud.put(CLOUD_DB_GZ_PATH, bytes)
        return cloud to bytes
    }

    /**
     * Whether [name] is an archive of this version's form ([CloudBackupForm.CURRENT]) stamped with [at]'s second; its id
     * is a fresh UUID, so only the stamp is compared.
     */
    private fun isArchiveMadeAt(name: String, at: Long): Boolean {
        val anyId = "00000000-0000-0000-0000-000000000000"
        return cloudBackupForm(name) == CloudBackupForm.CURRENT &&
            name.startsWith(cloudBackupPath(at, anyId).removePrefix("/").substringBefore(anyId))
    }

    private fun assertMigrated(cloud: FakeCloudStorage, original: ByteArray, vararg devicesSeeingTheStub: SyncDevice) {
        assertNotNull(cloud.bytesOf(SYNC_POINTER_PATH), "the pointer exists")
        assertTrue(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)), "keryx.db.gz is the stub")
        val backups = PreDeltaFiles.backups(cloud)
        assertTrue(backups.isNotEmpty(), "the pre-delta file is archived")
        backups.forEach { assertContentEquals(original, cloud.bytesOf(it), "$it holds the downloaded file unchanged") }
        for (d in devicesSeeingTheStub) {
            assertEquals(cloud.files.getValue(CLOUD_DB_GZ_NAME).rev, d.state(SYNC_STATE_KS_LEGACY_STUB_REV), "${d.label} recorded the stub")
        }
    }

    // ---- The migration ----

    @Test
    fun aDeviceMigratesAPreDeltaCloud() = slowTest {
        val (cloud, original) = legacyCloud()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)

        a.syncOk()

        // Everything in keryx.db.gz is merged, search text included; the tag and folder rows arrive
        // re-keyed onto their name-derived ids, so the feed's references move with them.
        assertTrue(a.db.hasFeed("lf1"))
        assertEquals(
            listOf(listOf(IdGenerator.folderId("Legacy folder"), "1", "ancient wisdom")),
            a.rows("SELECT f.folder_id, ar.is_read, ar.search_text FROM feeds f JOIN articles ar ON ar.feed_id = f.id WHERE f.id = 'lf1'"),
        )
        assertEquals(
            listOf(listOf(IdGenerator.tagId("Legacy tag"), null, null)),
            a.rows("SELECT tag_id FROM feed_tags WHERE feed_id = 'lf1' AND deleted_at IS NULL"),
        )
        assertEquals(listOf(listOf("45", null, null)), a.rows("SELECT value FROM global_settings WHERE key = 'read_timeout_seconds'"))
        assertTrue(a.rows("SELECT rowid FROM ks_search_pending").isEmpty())
        // The first base carries both the pre-delta rows and the device's own, and the pointer names it.
        val base = cloud.transportNames().single { it.kind == TransportFileKind.BASE }
        assertEquals(setOf("lf1", "fa"), transportFeeds(cloud, base))
        assertEquals(base.generation, generationOf(cloud))
        // Order: bodies, segment, base, pointer, archive, stub.
        assertEquals(6, cloud.written.size, "${cloud.written}")
        assertNotNull(BodyFileName.parse(cloud.written[0]))
        assertNotNull(TransportFileName.parseSegment(cloud.written[1]))
        assertEquals(listOf(base.fileName, "keryx-sync.json"), cloud.written.subList(2, 4))
        assertTrue(isArchiveMadeAt(cloud.written[4], now), cloud.written[4])
        assertEquals(CLOUD_DB_GZ_NAME, cloud.written[5])
        assertMigrated(cloud, original, a)

        // The next sync is quiet: the pointer and keryx.db.gz are checked, nothing is downloaded.
        val (metadata, downloads, writes) = Triple(cloud.metadataCount, cloud.downloadCount, cloud.written.size)
        a.syncOk()
        assertEquals(2, cloud.metadataCount - metadata)
        assertEquals(downloads, cloud.downloadCount)
        assertEquals(writes, cloud.written.size)

        // A second device joins the delta generation, records the stub, and sees everything.
        val b = device("b", cloud)
        b.syncOk()
        assertTrue(b.db.hasFeed("lf1") && b.db.hasFeed("fa"))
        assertEquals(generationOf(cloud), b.state(SYNC_STATE_KS_GENERATION))
        assertMigrated(cloud, original, a, b)
        assertEquals(1, PreDeltaFiles.backups(cloud).size, "only the migrating device archives")
    }

    /**
     * The migration re-keys the pre-delta file's tags and folders onto their name-derived ids, so a
     * row this device created under the same name — the same derived id — is the SAME row: one tag,
     * one folder, the feed's link and folder assignment intact.
     */
    /** Only Google Drive holds several files of one name; elsewhere there is nothing to list them for. */
    @Test
    fun theMigrationListsNoOtherCopiesWhereANameHoldsOneFile() = slowTest {
        val (cloud, original) = legacyCloud()
        val a = device("a", cloud)
        a.cloudOverride = {
            object : CloudStorage by cloud {
                override suspend fun list(prefix: String) =
                    if (prefix == CLOUD_DB_GZ_NAME) Result.Err(CloudStorageException("listing failed")) else cloud.list(prefix)
            }
        }
        a.syncOk()
        assertMigrated(cloud, original, a)
    }

    @Test
    fun aPreDeltaRowsSameNamedLocalCounterpartIsMetById() = slowTest {
        val (cloud, _) = legacyCloud()
        val a = device("a", cloud)
        a.db.insertTag(IdGenerator.tagId("Legacy tag"), "Legacy tag", now = 1)
        a.db.insertFolder(IdGenerator.folderId("Legacy folder"), "Legacy folder", now = 1)

        a.syncOk()

        assertEquals(1, a.db.tagsQueries.watchAll().executeAsList().size, "one tag")
        assertEquals(1, a.db.foldersQueries.watchAll().executeAsList().size, "one folder")
        assertEquals(
            listOf(listOf(IdGenerator.tagId("Legacy tag"), null, null)),
            a.rows("SELECT tag_id FROM feed_tags WHERE feed_id = 'lf1' AND deleted_at IS NULL"),
        )
        assertEquals(
            listOf(listOf(IdGenerator.folderId("Legacy folder"), null, null)),
            a.rows("SELECT folder_id FROM feeds WHERE id = 'lf1'"),
        )
    }

    @Test
    fun aPointerCreatedMeanwhileTurnsTheMigrationIntoAnOrdinaryJoin() = slowTest {
        val (cloud, original) = legacyCloud()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        val b = device("b", cloud)
        b.db.insertFeed("fb", now = 1)
        var nested = false
        a.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.AFTER_LEGACY_MERGE && !nested) {
                nested = true
                b.syncOk() // b migrates completely while a is between its merge and its pointer
            }
        }

        a.syncOk()
        a.repo.testHook = null

        val generation = generationOf(cloud)
        assertEquals(generation, b.state(SYNC_STATE_KS_GENERATION))
        assertEquals(generation, a.state(SYNC_STATE_KS_GENERATION), "a rejoined b's generation")
        assertMigrated(cloud, original, a, b)
        assertEquals(1, PreDeltaFiles.backups(cloud).size)
        b.syncOk()
        assertTrue(b.db.hasFeed("fa") && b.db.hasFeed("lf1"))
        assertTrue(a.db.hasFeed("fb"))
    }

    @Test
    fun aStubPlacedByAnotherDeviceFirstIsRecorded() = slowTest {
        val (cloud, original) = legacyCloud()
        val a = device("a", cloud)
        var planted = false
        a.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_STUB_UPLOAD && !planted) {
                planted = true
                cloud.put(CLOUD_DB_GZ_PATH, PreDeltaFiles.stub(), rev = "other-device-stub")
            }
        }

        a.syncOk()
        assertNull(a.state(SYNC_STATE_KS_LEGACY_STUB_REV), "left to the next sync")
        a.syncOk()

        assertEquals("other-device-stub", a.state(SYNC_STATE_KS_LEGACY_STUB_REV))
        assertEquals("other-device-stub", cloud.files.getValue(CLOUD_DB_GZ_NAME).rev, "the other device's stub is left in place")
        assertMigrated(cloud, original, a)
    }

    @Test
    fun anOlderBuildWritingBeforeTheStubIsMergedWithCaptureAndReachesOtherDevices() = slowTest {
        val (cloud, _) = legacyCloud()
        val a = device("a", cloud)
        var written = false
        a.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_STUB_UPLOAD && !written) {
                written = true
                // An older build syncs: its full upload replaces the file a just merged.
                cloud.put(
                    CLOUD_DB_GZ_PATH,
                    PreDeltaFiles.database(PreDeltaFiles.feed("lf1"), PreDeltaFiles.feed("old2"), PreDeltaFiles.article("oa", "old2")),
                )
            }
        }

        a.syncOk()
        a.repo.testHook = null
        assertFalse(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)), "not merged yet, so not replaced")
        a.syncOk()

        assertTrue(a.db.hasFeed("old2"))
        assertTrue(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)))
        assertEquals(cloud.files.getValue(CLOUD_DB_GZ_NAME).rev, a.state(SYNC_STATE_KS_LEGACY_STUB_REV))
        assertEquals(2, PreDeltaFiles.backups(cloud).size, "no stub was known yet, so both contents are archived")
        // Merged with capture on: its rows went out in a's next delta, not only into a's database.
        val delta = cloud.transportNames().single { it.kind == TransportFileKind.DELTA }
        assertTrue("old2" in transportFeeds(cloud, delta))
        assertTrue(a.outbox().isEmpty())

        val b = device("b", cloud)
        b.syncOk()
        assertTrue(b.db.hasFeed("old2"))
        assertEquals(1L, b.rows("SELECT COUNT(*) FROM articles WHERE id = 'oa'").single()[0]!!.toLong())
    }

    /** Where this device writes the compressed stub before uploading it. */
    private val SyncDevice.stubGz get() = File(tempDir, "ks-legacy-stub.db.gz")

    /**
     * Makes this device's stub preparation fail: an empty directory takes the compressed stub's
     * temporary path, so writing it fails the way a full disk would (on every OS, with no privilege
     * a symbolic link would need on Windows), while the cleanup can still delete it.
     */
    private fun SyncDevice.breakStubPreparation() {
        assertTrue(stubGz.mkdirs(), "the obstacle is in place")
    }

    @Test
    fun aFileThatKeepsChangingBeforeTheStubIsLeftToTheNextSync() = slowTest {
        val (cloud, _) = legacyCloud()
        val a = device("a", cloud)
        a.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_STUB_UPLOAD) {
                cloud.put(CLOUD_DB_GZ_PATH, PreDeltaFiles.database(PreDeltaFiles.feed("lf1"), PreDeltaFiles.feed("again")))
            }
        }

        repeat(2) { a.syncOk() }
        a.repo.testHook = null

        assertNull(a.state(SYNC_STATE_KS_LEGACY_STUB_REV))
        assertFalse(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)))
        // The next sync finishes the job.
        a.syncOk()
        assertTrue(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)))
        assertTrue(a.db.hasFeed("again"))
    }

    @Test
    fun aStubThatCannotBePreparedFailsTheMigrationTransientlyAndTheNextSyncFinishes() = slowTest {
        val (cloud, original) = legacyCloud()
        val a = device("a", cloud)
        a.breakStubPreparation()

        val result = a.repo.sync()

        assertIs<Result.Err>(result)
        assertIs<CloudStorageException>(result.exception)
        assertContentEquals(original, cloud.bytesOf(CLOUD_DB_GZ_PATH), "the pre-delta file is left as it was")
        assertNull(a.state(SYNC_STATE_KS_LEGACY_STUB_REV))
        assertNotNull(a.repo.lastSyncError.value, "the failure is reported like any other sync failure")
        assertFalse(a.stubGz.exists(), "the failed attempt cleaned up after itself")

        a.syncOk()

        assertMigrated(cloud, original, a)
    }

    @Test
    fun aCrashAfterAnyMigrationStepConvergesOnTheNextSync() = slowTest {
        val points = listOf(
            SyncHookPoint.AFTER_LEGACY_MERGE,
            SyncHookPoint.BEFORE_SEND_UPLOAD,
            SyncHookPoint.AFTER_SEND_UPLOAD,
            SyncHookPoint.AFTER_SEND_COMMIT,
            SyncHookPoint.AFTER_POINTER_CREATE,
            SyncHookPoint.BEFORE_LEGACY_BACKUP,
            SyncHookPoint.BEFORE_STUB_UPLOAD,
            SyncHookPoint.AFTER_STUB_UPLOAD,
        )
        for (point in points) {
            val (cloud, original) = legacyCloud()
            val a = device("a-$point", cloud)
            a.db.insertFeed("fa", now = 1)
            var crashed = false
            a.repo.testHook = { p, _ ->
                if (p == point && !crashed) {
                    crashed = true
                    throw SimulatedCrash()
                }
            }
            assertFailsWith<SimulatedCrash> { a.repo.sync() }
            assertTrue(crashed, "$point was reached")
            a.restart()

            a.syncOk()

            assertTrue(a.db.hasFeed("lf1"), "$point")
            assertMigrated(cloud, original, a)
            val writes = cloud.written.size
            a.syncOk()
            assertEquals(writes, cloud.written.size, "$point: the sync after recovering is quiet")
            val b = device("b-$point", cloud)
            b.syncOk()
            assertTrue(b.db.hasFeed("lf1") && b.db.hasFeed("fa"), "$point: a second device sees everything")
            // A first device stopped after sending into its generation and before creating the pointer replaces that
            // generation in its next sync (it never points at a generation that already has files): the one it left
            // carries a marker or a receipt naming the current generation, so it goes after the grace period.
            val current = generationOf(cloud)
            val marked = cloud.names().mapNotNull(StaleCloudFiles::markerGeneration).toSet() +
                cloud.names().mapNotNull { SyncFileNames.receiptMarker(it)?.takeIf { r -> r.into == current }?.generation }
            val left = cloud.transportNames().map { it.generation }.toSet() - current
            assertTrue(marked.containsAll(left), "$point: every generation besides the current one is retired: $left, $marked")
        }
    }

    /**
     * A first device migrating the pre-delta file stops after its base reached the cloud and before it created the
     * pointer. Its next sync replaces that generation by a new one (it never points at a generation that already has
     * files with no pointer in place) — and the migration's archive and stub still follow, as for a first device.
     */
    @Test
    fun aMigrationStoppedBeforeThePointerReplacesItsGenerationAndStillArchivesTheFile() = slowTest {
        val (cloud, original) = legacyCloud()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        var crashed = false
        a.repo.testHook = { p, _ ->
            if (p == SyncHookPoint.AFTER_SEND_COMMIT && !crashed) {
                crashed = true
                throw SimulatedCrash()
            }
        }
        assertFailsWith<SimulatedCrash> { a.repo.sync() }
        val own = checkNotNull(a.state(SYNC_STATE_KS_GENERATION))
        assertNull(cloud.bytesOf(SYNC_POINTER_PATH), "stopped before the pointer")
        assertFalse(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)), "and before the stub")
        a.restart()

        a.syncOk()

        val fresh = generationOf(cloud)
        assertTrue(fresh != own, "a new generation")
        val receiptTargets = cloud.names().mapNotNullTo(mutableSetOf()) { SyncFileNames.receiptMarker(it)?.takeIf { r -> r.generation == own }?.into }
        assertEquals(setOf(fresh), receiptTargets, "the interrupted one is retired by a receipt naming the new one: ${cloud.names()}")
        assertTrue(a.db.hasFeed("lf1") && a.db.hasFeed("fa"))
        assertMigrated(cloud, original, a)
        val b = device("b", cloud)
        b.syncOk()
        assertTrue(b.db.hasFeed("lf1") && b.db.hasFeed("fa"), "a second device sees everything")
    }

    // ---- The legacy watch ----

    @Test
    fun theLegacyWatchAbsorbsAFullDatabaseWrittenOverTheStubAndPutsTheStubBack() = slowTest {
        val (cloud, _) = legacyCloud()
        val a = device("a", cloud)
        a.syncOk()
        val b = device("b", cloud)
        b.syncOk()
        // Google Drive's non-atomic revision check: an older build's upload replaced the stub.
        cloud.put(CLOUD_DB_GZ_PATH, PreDeltaFiles.database(PreDeltaFiles.feed("late"), PreDeltaFiles.article("lt", "late")))

        a.syncOk()

        assertTrue(a.db.hasFeed("late"))
        assertTrue(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)))
        assertEquals(cloud.files.getValue(CLOUD_DB_GZ_NAME).rev, a.state(SYNC_STATE_KS_LEGACY_STUB_REV))
        assertEquals(1, PreDeltaFiles.backups(cloud).size)
        b.syncOk()
        assertTrue(b.db.hasFeed("late"), "the absorbed rows reach other devices as a delta")
        assertEquals(cloud.files.getValue(CLOUD_DB_GZ_NAME).rev, b.state(SYNC_STATE_KS_LEGACY_STUB_REV))
    }

    @Test
    fun aStubWithoutAPointerIsRecordedAndTheDeviceStartsAsTheFirstOne() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.put(CLOUD_DB_GZ_PATH, PreDeltaFiles.stub(), rev = "stub-1")
        val a = device("a", cloud)

        a.syncOk()

        assertEquals("stub-1", a.state(SYNC_STATE_KS_LEGACY_STUB_REV))
        assertNotNull(cloud.bytesOf(SYNC_POINTER_PATH))
        assertTrue(PreDeltaFiles.backups(cloud).isEmpty())
        assertEquals("stub-1", cloud.files.getValue(CLOUD_DB_GZ_NAME).rev)
    }

    /**
     * A joined device's legacy watch downloads a stub of a revision it has not recorded, and reading it to tell whether
     * it is the stub fails locally — the unpacked file removed right before the check ([SyncHookPoint.BEFORE_STUB_CHECK]).
     * The sync fails transiently rather than taking the stub for a full database, whose `user_version` would read as too
     * new; nothing is recorded or written. The next sync recognizes the stub and records its revision.
     */
    @Test
    fun theLegacyWatchFailsTransientlyWhenReadingTheDownloadedStubFailsLocally() = slowTest {
        val (cloud, _) = legacyCloud()
        val a = device("a", cloud)
        a.syncOk()
        val recorded = checkNotNull(a.state(SYNC_STATE_KS_LEGACY_STUB_REV))
        val stub = PreDeltaFiles.stub()
        cloud.put(CLOUD_DB_GZ_PATH, stub, rev = "stub-2")
        val writesBefore = cloud.written.count { it == CLOUD_DB_GZ_NAME }
        var removed = 0
        a.repo.testHook = { point, name ->
            if (point == SyncHookPoint.BEFORE_STUB_CHECK && name == CLOUD_DB_GZ_PATH) {
                a.tempDir.listFiles { f -> f.name.startsWith("ks-legacy-") && f.name.endsWith(".db") }.orEmpty().forEach {
                    if (it.delete()) removed++
                }
            }
        }

        val result = a.repo.sync()
        a.repo.testHook = null

        assertTrue(removed > 0, "the unpacked file was removed")
        assertIs<Result.Err>(result, "$result")
        assertIs<CloudStorageException>(result.exception, "not SchemaVersionException: ${result.exception}")
        assertEquals(recorded, a.state(SYNC_STATE_KS_LEGACY_STUB_REV), "the downloaded revision is not recorded")
        assertEquals("stub-2", cloud.files.getValue(CLOUD_DB_GZ_NAME).rev, "keryx.db.gz is not replaced")
        assertContentEquals(stub, cloud.bytesOf(CLOUD_DB_GZ_PATH))
        assertEquals(writesBefore, cloud.written.count { it == CLOUD_DB_GZ_NAME }, "keryx.db.gz is not written")
        assertEquals(1, PreDeltaFiles.backups(cloud).size, "nothing more is archived")

        a.syncOk()

        assertEquals("stub-2", a.state(SYNC_STATE_KS_LEGACY_STUB_REV))
        assertEquals("stub-2", cloud.files.getValue(CLOUD_DB_GZ_NAME).rev)
        assertEquals(1, PreDeltaFiles.backups(cloud).size)
    }

    // ---- Unusable pre-delta files ----

    private suspend fun TestScope.assertRejectedBeforeAnyChange(bytes: ByteArray, expected: kotlin.reflect.KClass<out Exception>) {
        val cloud = FakeCloudStorage()
        cloud.put(CLOUD_DB_GZ_PATH, bytes)
        val a = device("a-${expected.simpleName}-${devices.size}", cloud)
        a.db.insertFeed("fa", now = 1)
        val feedsBefore = a.rows("SELECT id FROM feeds")

        val result = a.repo.sync()

        assertIs<Result.Err>(result)
        assertTrue(expected.isInstance(result.exception), "${result.exception}")
        assertEquals(feedsBefore, a.rows("SELECT id FROM feeds"), "nothing merged")
        assertEquals(setOf(CLOUD_DB_GZ_NAME), cloud.names(), "nothing written")
        assertEquals(0L, a.capture().enabled)
        assertNull(a.state(SYNC_STATE_KS_LEGACY_STUB_REV))
    }

    @Test
    fun aCorruptPreDeltaFileIsIncompatibleAndNothingIsMerged() = slowTest {
        assertRejectedBeforeAnyChange(byteArrayOf(1, 2, 3), CloudDataIncompatibleException::class)
        // A well-formed database whose stamp holds text (check 7) is just as unusable.
        assertRejectedBeforeAnyChange(
            PreDeltaFiles.database(PreDeltaFiles.feed("lf1"), "UPDATE feeds SET updated_at = 'soon'"),
            CloudDataIncompatibleException::class,
        )
        // A dangling reference (check 9): an article whose feed is not in the file.
        assertRejectedBeforeAnyChange(PreDeltaFiles.database(PreDeltaFiles.article("orphan", "nofeed")), CloudDataIncompatibleException::class)
    }

    @Test
    fun aCorruptPreDeltaFileIsDownloadedTwiceBeforeItIsJudgedCorrupt() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.put(CLOUD_DB_GZ_PATH, byteArrayOf(9, 9, 9))
        val a = device("a", cloud)
        assertIs<Result.Err>(a.repo.sync())
        assertEquals(2, cloud.downloadCount)
    }

    @Test
    fun aNewerPreDeltaDatabaseAsksForAnUpdate() = slowTest {
        assertRejectedBeforeAnyChange(PreDeltaFiles.database(PreDeltaFiles.feed("lf1"), userVersion = 7), SchemaVersionException::class)
        // user_version 1000 makes a stub only when the file is empty.
        assertRejectedBeforeAnyChange(PreDeltaFiles.database(PreDeltaFiles.feed("lf1"), userVersion = 1000), SchemaVersionException::class)
    }

    // ---- Reset ----

    private suspend fun SyncDevice.resetOk() {
        val result = repo.resetCloudData()
        assertIs<Result.Ok<Unit>>(result, "$label: $result")
    }

    /** A migrated cloud whose `keryx.db.gz` was then overwritten by [unusable]; [a] and [b] synced before that. */
    private suspend fun TestScope.migratedThenOverwritten(unusable: ByteArray): Triple<FakeCloudStorage, SyncDevice, SyncDevice> {
        val (cloud, _) = legacyCloud()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val b = device("b", cloud)
        b.syncOk()
        cloud.put(CLOUD_DB_GZ_PATH, unusable, rev = "unusable")
        now += 60_000 // the reset's archive gets a name of its own, not the migration's
        return Triple(cloud, a, b)
    }

    private fun assertArchivedAndStubbed(cloud: FakeCloudStorage, unusable: ByteArray, vararg devices: SyncDevice) {
        assertTrue(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)), "keryx.db.gz is the stub again")
        assertTrue(
            PreDeltaFiles.backups(cloud).any { cloud.bytesOf(it)!!.contentEquals(unusable) },
            "a .bak holds the unusable file's raw bytes",
        )
        for (d in devices) {
            assertEquals(cloud.files.getValue(CLOUD_DB_GZ_NAME).rev, d.state(SYNC_STATE_KS_LEGACY_STUB_REV), "${d.label} recorded the stub")
        }
    }

    @Test
    fun aResetUnblocksSyncingFromACorruptPreDeltaFile() = slowTest {
        val corrupt = byteArrayOf(1, 2, 3)
        val (cloud, a, b) = migratedThenOverwritten(corrupt)
        val blocked = a.repo.sync()
        assertIs<Result.Err>(blocked)
        assertIs<CloudDataIncompatibleException>(blocked.exception)

        a.resetOk()

        assertArchivedAndStubbed(cloud, corrupt, a)
        assertEquals(2, PreDeltaFiles.backups(cloud).size, "the migration's archive and the reset's")
        assertTrue(isArchiveMadeAt(PreDeltaFiles.backups(cloud).max(), now), "the reset's is the later one")
        a.syncOk()
        b.syncOk()
        assertArchivedAndStubbed(cloud, corrupt, a, b)
        assertTrue(b.db.hasFeed("fa") && b.db.hasFeed("lf1"))
    }

    @Test
    fun aResetArchivesAnUnusableFullDatabaseWithoutMergingIt() = slowTest {
        // A dangling reference fails validation (check 9), so the legacy watch cannot absorb it.
        val unusable = PreDeltaFiles.database(PreDeltaFiles.feed("never"), PreDeltaFiles.article("orphan", "nofeed"))
        val (cloud, a, b) = migratedThenOverwritten(unusable)
        assertIs<Result.Err>(a.repo.sync())

        a.resetOk()

        assertArchivedAndStubbed(cloud, unusable, a)
        assertFalse(a.db.hasFeed("never"), "a reset merges nothing")
        a.syncOk()
        b.syncOk()
        assertFalse(b.db.hasFeed("never"))
    }

    @Test
    fun aResetLeavesAValidStubInPlaceAndRecordsIt() = slowTest {
        val (cloud, original) = legacyCloud()
        val a = device("a", cloud)
        a.syncOk()
        val stubRev = cloud.files.getValue(CLOUD_DB_GZ_NAME).rev
        now += 60_000
        // A device that has never seen the stub resets: it records it and writes nothing to it.
        val b = device("b", cloud)
        val stubWritesBefore = cloud.written.count { it == CLOUD_DB_GZ_NAME }

        b.resetOk()
        a.resetOk()

        assertEquals(stubRev, cloud.files.getValue(CLOUD_DB_GZ_NAME).rev, "the stub is left in place")
        assertEquals(stubWritesBefore, cloud.written.count { it == CLOUD_DB_GZ_NAME })
        assertEquals(stubRev, a.state(SYNC_STATE_KS_LEGACY_STUB_REV))
        assertEquals(stubRev, b.state(SYNC_STATE_KS_LEGACY_STUB_REV))
        assertMigrated(cloud, original, a, b)
        assertEquals(1, PreDeltaFiles.backups(cloud).size, "nothing more is archived")
    }

    /**
     * A device that has never seen the stub resets, and reading the stub it downloaded fails locally — the unpacked file
     * removed right after the unpack ([SyncHookPoint.AFTER_UNPACK]) — so it cannot tell whether it is the stub: the reset
     * fails transiently, archiving and replacing nothing, rather than taking the stub for a file to archive. The next
     * reset records the stub and leaves it in place.
     */
    @Test
    fun aResetThatCannotReadTheDownloadedStubFailsTransientlyWithoutReplacingIt() = slowTest {
        val (cloud, _) = legacyCloud()
        val a = device("a", cloud)
        a.syncOk()
        val stubRev = cloud.files.getValue(CLOUD_DB_GZ_NAME).rev
        now += 60_000
        val b = device("b", cloud)
        var removed = 0
        b.repo.testHook = { point, name ->
            if (point == SyncHookPoint.AFTER_UNPACK && name == CLOUD_DB_GZ_PATH) {
                b.tempDir.listFiles { f -> f.name.startsWith("ks-legacy-") && f.name.endsWith(".db") }.orEmpty().forEach {
                    if (it.delete()) removed++
                }
            }
        }

        val result = b.repo.resetCloudData()
        b.repo.testHook = null

        assertTrue(removed > 0, "the unpacked file was removed")
        assertIs<Result.Err>(result, "$result")
        assertIs<CloudStorageException>(result.exception)
        assertEquals(stubRev, cloud.files.getValue(CLOUD_DB_GZ_NAME).rev, "the stub is not replaced")
        assertEquals(1, PreDeltaFiles.backups(cloud).size, "nothing more is archived")
        assertNull(b.state(SYNC_STATE_KS_LEGACY_STUB_REV))

        b.resetOk()

        assertEquals(stubRev, cloud.files.getValue(CLOUD_DB_GZ_NAME).rev, "the stub is left in place")
        assertEquals(stubRev, b.state(SYNC_STATE_KS_LEGACY_STUB_REV))
        assertEquals(1, PreDeltaFiles.backups(cloud).size)
    }

    @Test
    fun aResetWithNoPreDeltaFileWritesNone() = slowTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()

        a.resetOk()

        assertNull(cloud.bytesOf(CLOUD_DB_GZ_PATH))
        assertTrue(PreDeltaFiles.backups(cloud).isEmpty())
        assertNull(a.state(SYNC_STATE_KS_LEGACY_STUB_REV))
        a.syncOk()
    }

    @Test
    fun aPreDeltaFileChangingBeforeTheResetsStubIsArchivedAgain() = slowTest {
        val corrupt = byteArrayOf(1, 2, 3)
        val rewritten = byteArrayOf(4, 5, 6, 7)
        val (cloud, a, _) = migratedThenOverwritten(corrupt)
        var planted = false
        a.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_STUB_UPLOAD && !planted) {
                planted = true
                cloud.put(CLOUD_DB_GZ_PATH, rewritten, rev = "rewritten")
                now += 1_000
            }
        }

        a.resetOk()
        a.repo.testHook = null

        assertTrue(planted)
        assertArchivedAndStubbed(cloud, corrupt, a)
        assertArchivedAndStubbed(cloud, rewritten, a)
        a.syncOk()
    }

    @Test
    fun aPreDeltaFileChangingWithinTheSameSecondIsStillArchivedUnderTheNextFreeName() = slowTest {
        val corrupt = byteArrayOf(1, 2, 3)
        val rewritten = byteArrayOf(4, 5, 6, 7)
        val (cloud, a, _) = migratedThenOverwritten(corrupt)
        var planted = false
        a.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_STUB_UPLOAD && !planted) {
                planted = true
                // Same wall-clock second: the second archive's name collides with the first's.
                cloud.put(CLOUD_DB_GZ_PATH, rewritten, rev = "rewritten")
            }
        }

        a.resetOk()
        a.repo.testHook = null

        assertTrue(planted)
        assertArchivedAndStubbed(cloud, corrupt, a)
        assertArchivedAndStubbed(cloud, rewritten, a)
    }

    @Test
    fun aPreDeltaFileThatKeepsChangingFailsTheResetTransientlyAndTheNextResetFinishes() = slowTest {
        val corrupt = byteArrayOf(1, 2, 3)
        val (cloud, a, _) = migratedThenOverwritten(corrupt)
        val stubRevBefore = a.state(SYNC_STATE_KS_LEGACY_STUB_REV)
        var round = 0
        a.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_STUB_UPLOAD) {
                cloud.put(CLOUD_DB_GZ_PATH, byteArrayOf(9, round++.toByte()))
                now += 1_000
            }
        }

        val result = a.repo.resetCloudData()
        a.repo.testHook = null

        assertIs<Result.Err>(result)
        assertIs<CloudStorageException>(result.exception)
        assertEquals(SYNC_MAX_RETRY, round)
        assertContentEquals(byteArrayOf(9, (round - 1).toByte()), cloud.bytesOf(CLOUD_DB_GZ_PATH), "the last write is not replaced")
        assertEquals(stubRevBefore, a.state(SYNC_STATE_KS_LEGACY_STUB_REV))
        val last = cloud.bytesOf(CLOUD_DB_GZ_PATH)!!
        now += 60_000

        a.resetOk()

        assertArchivedAndStubbed(cloud, last, a)
        a.syncOk()
    }

    @Test
    fun aResetThatCannotDownloadThePreDeltaFileFailsWithoutReplacingIt() = slowTest {
        val corrupt = byteArrayOf(1, 2, 3)
        val (cloud, a, _) = migratedThenOverwritten(corrupt)
        cloud.downloadHook = { name ->
            if (name == CLOUD_DB_GZ_NAME) cloud.queueDownload(Result.Err(CloudStorageException("HTTP 503")))
        }

        val result = a.repo.resetCloudData()

        assertIs<Result.Err>(result)
        assertIs<CloudStorageException>(result.exception)
        assertContentEquals(corrupt, cloud.bytesOf(CLOUD_DB_GZ_PATH), "never replaced unarchived")
        assertEquals(1, PreDeltaFiles.backups(cloud).size)
        cloud.downloadHook = null

        a.resetOk()

        assertArchivedAndStubbed(cloud, corrupt, a)
    }

    @Test
    fun aResetThatCannotPrepareTheStubFailsTransientlyWithoutReplacingThePreDeltaFile() = slowTest {
        val corrupt = byteArrayOf(1, 2, 3)
        val (cloud, a, _) = migratedThenOverwritten(corrupt)
        a.breakStubPreparation()

        val result = a.repo.resetCloudData()

        assertIs<Result.Err>(result)
        assertIs<CloudStorageException>(result.exception)
        assertContentEquals(corrupt, cloud.bytesOf(CLOUD_DB_GZ_PATH), "the pre-delta file is left as it was")
        assertNotNull(a.repo.lastSyncError.value, "the failure is reported like any other reset failure")
        assertFalse(a.stubGz.exists(), "the failed attempt cleaned up after itself")

        a.resetOk()

        assertArchivedAndStubbed(cloud, corrupt, a)
    }

    @Test
    fun aCrashDuringTheResetsPreDeltaStepConvergesOnTheNextResetOrSync() = slowTest {
        val points = listOf(SyncHookPoint.BEFORE_LEGACY_BACKUP, SyncHookPoint.BEFORE_STUB_UPLOAD, SyncHookPoint.AFTER_STUB_UPLOAD)
        for (point in points) {
            val corrupt = byteArrayOf(1, 2, 3)
            val (cloud, a, b) = migratedThenOverwritten(corrupt)
            var crashed = false
            a.repo.testHook = { p, _ ->
                if (p == point && !crashed) {
                    crashed = true
                    throw SimulatedCrash()
                }
            }
            assertFailsWith<SimulatedCrash> { a.repo.resetCloudData() }
            assertTrue(crashed, "$point was reached")
            a.restart()

            if (point == SyncHookPoint.AFTER_STUB_UPLOAD) {
                // The stub is in place: the legacy watch records it.
                a.syncOk()
            } else {
                assertIs<Result.Err>(a.repo.sync(), "$point: still blocked until the reset is repeated")
                now += 1_000
                a.resetOk()
                a.syncOk()
            }

            assertArchivedAndStubbed(cloud, corrupt, a)
            b.syncOk()
            assertArchivedAndStubbed(cloud, corrupt, a, b)
            devices.forEach { it.close() }
            devices.clear()
        }
    }

    /**
     * A disconnect stops a reset, but not between its pointer write and the replacement of the unusable `keryx.db.gz`:
     * the other devices, which go on syncing there, would be left with a file only another reset could remove.
     */
    @Test
    fun aDisconnectLetsAResetWhosePointerIsWrittenReplaceThePreDeltaFile() = slowTest {
        for (atPointer in listOf(true, false)) {
            val corrupt = byteArrayOf(1, 2, 3)
            val (cloud, a, b) = migratedThenOverwritten(corrupt)
            val generation = generationOf(cloud)
            val reached = CompletableDeferred<Unit>()
            val goOn = CompletableDeferred<Unit>()
            // The disconnect comes once the write has landed, before its answer is back.
            val held = object : CloudStorage by cloud {
                override suspend fun upload(path: String, sourcePath: String, expectedRev: String?): Result<CloudFileMeta> {
                    val written = cloud.upload(path, sourcePath, expectedRev)
                    if (atPointer && path == SYNC_POINTER_PATH) {
                        reached.complete(Unit)
                        goOn.await()
                    }
                    return written
                }
            }
            a.cloudOverride = { held }
            a.repo.testHook = { point, _ ->
                if (!atPointer && point == SyncHookPoint.BEFORE_LEGACY_BACKUP) {
                    reached.complete(Unit)
                    goOn.await()
                }
            }
            var result: Result<Unit>? = null
            val resetting = launch { result = a.repo.resetCloudData() }
            reached.await()
            assertNotEquals(generation, generationOf(cloud), "precondition: the pointer is written")

            val leaving = launch { a.repo.clearSyncFailureState() }
            runCurrent()
            goOn.complete(Unit)
            leaving.join()
            resetting.join()

            assertIs<Result.Ok<Unit>>(result, "the reset was carried out")
            assertNull(a.state(SYNC_STATE_KS_GENERATION))
            assertTrue(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)), "at the pointer: $atPointer")
            b.syncOk()
            assertArchivedAndStubbed(cloud, corrupt, b)
            devices.forEach { it.close() }
            devices.clear()
        }
    }

    /** Larger than a device downloads, the file cannot be read or copied: it is renamed instead, as it is. */
    @Test
    fun aResetArchivesAPreDeltaFileTooLargeToDownloadByRenamingIt() = slowTest {
        for (rewritten in listOf(false, true)) {
            // The provider may tell which file the download met; it has changed by the time of the rename.
            var downloadedRev = if (rewritten) "met-by-the-download" else null
            var resetting = false
            val huge = byteArrayOf(1, 2, 3)
            val (cloud, a, b) = migratedThenOverwritten(huge)
            cloud.downloadHook = { name ->
                if (name == CLOUD_DB_GZ_NAME && cloud.bytesOf(CLOUD_DB_GZ_PATH).contentEquals(huge)) {
                    cloud.queueDownload(Result.Err(CloudDownloadTooLargeException("too large", downloadedRev)))
                    if (resetting) downloadedRev = null
                }
            }
            assertIs<Result.Err>(b.repo.sync(), "precondition: it blocks every sync")
            // Last written long ago, which a rename does not change: the archive must not go by that age.
            val before = cloud.serverClock
            cloud.serverClock = { before() + KS_STALE_GENERATION_GRACE_MS + 1 }
            // An older build writes the file again right after the rename: its changes are merged, not archived.
            val again = PreDeltaFiles.database(PreDeltaFiles.feed("again"))
            var planted = false
            cloud.metadataHook = { path ->
                if (rewritten && !planted && path == CLOUD_DB_GZ_PATH && PreDeltaFiles.backups(cloud).any { cloud.bytesOf(it).contentEquals(huge) }) {
                    planted = true
                    cloud.put(CLOUD_DB_GZ_PATH, again)
                    now += 1_000
                }
            }

            val seenRev: String = assertNotNull(cloud.files[CLOUD_DB_GZ_NAME]).rev
            resetting = true
            a.resetOk()
            assertEquals(listOfNotNull("met-by-the-download".takeIf { rewritten }, seenRev), cloud.renamedRevs)
            if (rewritten && !planted) cloud.put(CLOUD_DB_GZ_PATH, again)
            cloud.metadataHook = null

            assertTrue(PreDeltaFiles.backups(cloud).any { cloud.bytesOf(it).contentEquals(huge) })
            assertContentEquals(if (rewritten) again else null, cloud.bytesOf(CLOUD_DB_GZ_PATH))
            repeat(2) { listOf(b, a).forEach { it.syncOk() } }
            assertEquals(rewritten, a.db.hasFeed("again") && b.db.hasFeed("again"))
            assertTrue(PreDeltaFiles.backups(cloud).any { cloud.bytesOf(it).contentEquals(huge) }, "the only copy is kept")

            // An older build that still writes its whole database there is taken in and stopped by the stub, as ever.
            cloud.put(CLOUD_DB_GZ_PATH, PreDeltaFiles.database(PreDeltaFiles.feed("old")))
            now += 1_000
            repeat(2) { listOf(b, a).forEach { it.syncOk() } }
            assertTrue(a.db.hasFeed("old") && b.db.hasFeed("old"))
            assertTrue(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)))
            devices.forEach { it.close() }
            devices.clear()
        }
    }

    /**
     * Stopped right after that rename, a reset leaves nothing that blocks a sync, and no stub. What an older build writes
     * there since is merged by a sync, but only archived by another reset: hence a sync first.
     */
    @Test
    fun aResetStoppedAfterRenamingThePreDeltaFileIsFollowedByASyncNotByAnotherReset() = slowTest {
        for (crash in listOf(true, false)) for ((rewritten, resetAgain) in listOf(false to false, true to false, true to true)) {
            val case = "crash: $crash, rewritten: $rewritten, reset again: $resetAgain"
            val huge = byteArrayOf(1, 2, 3)
            val (cloud, a, b) = migratedThenOverwritten(huge)
            cloud.downloadHook = { name ->
                if (name == CLOUD_DB_GZ_NAME && cloud.bytesOf(name).contentEquals(huge)) {
                    cloud.queueDownload(Result.Err(CloudDownloadTooLargeException("too large")))
                }
            }
            var stopped = false
            cloud.metadataHook = { path ->
                if (!stopped && path == CLOUD_DB_GZ_PATH && PreDeltaFiles.backups(cloud).any { cloud.bytesOf(it).contentEquals(huge) }) {
                    stopped = true
                    if (crash) throw SimulatedCrash()
                    cloud.queueMetadata(Result.Err(CloudStorageException("connection lost")))
                }
            }

            if (crash) {
                assertFailsWith<SimulatedCrash>(case) { a.repo.resetCloudData() }
                a.restart()
            } else {
                assertIs<CloudStorageException>(assertIs<Result.Err>(a.repo.resetCloudData(), case).exception, case)
            }
            assertTrue(stopped, case)
            assertNull(cloud.bytesOf(CLOUD_DB_GZ_PATH), case)
            val again = PreDeltaFiles.database(PreDeltaFiles.feed("again"))
            if (rewritten) cloud.put(CLOUD_DB_GZ_PATH, again)
            now += 1_000

            if (resetAgain) a.resetOk()
            repeat(2) { listOf(a, b).forEach { it.syncOk() } }

            val merged = rewritten && !resetAgain
            assertEquals(listOf(merged, merged), listOf(a, b).map { it.db.hasFeed("again") }, case)
            if (rewritten) {
                assertTrue(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)), case)
            } else {
                assertNull(cloud.bytesOf(CLOUD_DB_GZ_PATH), case)
            }
            val archived = PreDeltaFiles.backups(cloud).filter { cloud.bytesOf(it).contentEquals(again) }
            assertEquals(if (resetAgain) listOf(CloudBackupForm.CURRENT) else emptyList(), archived.map { cloudBackupForm(it) }, case)
            assertEquals(1, PreDeltaFiles.backups(cloud).count { cloud.bytesOf(it).contentEquals(huge) }, case)
            devices.forEach { it.close() }
            devices.clear()
        }
    }

    /** Two resets met the same file; the other one has renamed it, and an older build has written its database since. */
    @Test
    fun aResetLeavesAReadableFileThatReplacedTheOneTooLargeToTheNextSync() = slowTest {
        val huge = byteArrayOf(1, 2, 3)
        val (cloud, a, b) = migratedThenOverwritten(huge)
        val again = PreDeltaFiles.database(PreDeltaFiles.feed("again"))
        var replaced = false
        cloud.downloadHook = { name ->
            if (name == CLOUD_DB_GZ_NAME && !replaced) {
                replaced = true
                val rev = assertNotNull(cloud.files[CLOUD_DB_GZ_NAME]).rev
                cloud.queueDownload(Result.Err(CloudDownloadTooLargeException("too large", rev)))
                assertIs<Result.Ok<Unit>>(cloud.rename(CLOUD_DB_GZ_PATH, "/keryx-20260811-103000-1.db.gz.bak", rev))
                cloud.put(CLOUD_DB_GZ_PATH, again)
                now += 1_000
            }
        }

        a.resetOk()

        assertTrue(replaced)
        assertContentEquals(again, cloud.bytesOf(CLOUD_DB_GZ_PATH))
        repeat(2) { listOf(b, a).forEach { it.syncOk() } }
        assertTrue(a.db.hasFeed("again") && b.db.hasFeed("again"))
    }

    /** The same, but what replaced it cannot be merged: left in place, it would block every sync. */
    @Test
    fun aResetArchivesAnUnusableFileThatReplacedTheOneTooLarge() = slowTest {
        val unusableFiles = listOf(
            byteArrayOf(4, 5),
            PreDeltaFiles.database(PreDeltaFiles.article("orphan", "nofeed")),
            PreDeltaFiles.database(PreDeltaFiles.feed("lf1"), userVersion = 7),
            // Valid as it is, but its migration fails: the table it creates is already there.
            PreDeltaFiles.database(PreDeltaFiles.feed("lf1"), "CREATE TABLE feed_fetch_state (feed_id TEXT)"),
        )
        for (unusable in unusableFiles) {
            val (cloud, a, b) = migratedThenOverwritten(byteArrayOf(1, 2, 3))
            var replaced = false
            cloud.downloadHook = { name ->
                if (name == CLOUD_DB_GZ_NAME && !replaced) {
                    replaced = true
                    cloud.queueDownload(Result.Err(CloudDownloadTooLargeException("too large")))
                    cloud.put(CLOUD_DB_GZ_PATH, unusable)
                    now += 1_000
                }
            }

            a.resetOk()

            assertTrue(replaced)
            assertArchivedAndStubbed(cloud, unusable, a)
            b.syncOk()
            devices.forEach { it.close() }
            devices.clear()
        }
    }

    /** Google Drive can hold several files of the name: with one renamed, the next one shows. */
    @Test
    fun aResetRenamesEveryFileTooLargeToDownload() = slowTest {
        for (count in listOf(2, SYNC_MAX_RETRY, SYNC_MAX_RETRY + 1)) {
            val huge = byteArrayOf(1, 2, 3)
            val (cloud, a, b) = migratedThenOverwritten(huge)
            var left = count - 1
            cloud.downloadHook = { name ->
                if (name == CLOUD_DB_GZ_NAME) cloud.queueDownload(Result.Err(CloudDownloadTooLargeException("too large")))
            }
            cloud.metadataHook = { path ->
                if (path == CLOUD_DB_GZ_PATH && cloud.bytesOf(path) == null && left > 0) {
                    left--
                    cloud.put(CLOUD_DB_GZ_PATH, huge)
                }
            }

            // One more than a reset looks at still blocks every sync: that reset must not pass for complete.
            if (count > SYNC_MAX_RETRY) assertIs<CloudStorageException>(assertIs<Result.Err>(a.repo.resetCloudData()).exception)
            a.resetOk()

            assertEquals(count, PreDeltaFiles.backups(cloud).count { cloud.bytesOf(it).contentEquals(huge) })
            assertNull(cloud.bytesOf(CLOUD_DB_GZ_PATH))
            b.syncOk()
            devices.forEach { it.close() }
            devices.clear()
        }
    }

    /** Google Drive's listing still shows the file renamed first, whose lower id hides the other one of the name. */
    @Test
    fun aResetOnGoogleDriveRenamesACopyThatALaggingListingHides() = slowTest {
        val drive = DriveEmulator()
        val limit = 1_000_000L
        val storage = GoogleDriveStorage(drive.client(), accessTokenProvider = { Result.Ok("tok") }, maxDownloadBytes = limit)
        val a = SyncDevice("a", storage, clock, backgroundScope, ids).also { devices += it }
        a.db.insertFeed("f1")
        a.syncOk()
        val huge = List(2) { drive.put(CLOUD_DB_GZ_NAME, ByteArray(limit.toInt() + 1)) }
        assertIs<CloudDownloadTooLargeException>(assertIs<Result.Err>(a.repo.sync()).exception, "precondition: they block every sync")

        drive.renamesLag = true
        a.resetOk()

        assertTrue(huge.none { drive.files.getValue(it).name == CLOUD_DB_GZ_NAME })
        drive.renamesLag = false
        a.syncOk()
    }

    /** Two older builds created the file at once and neither copy was deleted; their devices never sync again. */
    @Test
    fun theMigrationTakesInEveryFileOfTheNameOnGoogleDrive() = slowTest {
        for (third in listOf(null, byteArrayOf(1, 2, 3), ByteArray(1_000_001))) {
            val drive = DriveEmulator()
            drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("one")))
            third?.let { drive.put(CLOUD_DB_GZ_NAME, it) }
            val two = PreDeltaFiles.database(PreDeltaFiles.feed("two"))
            drive.put(CLOUD_DB_GZ_NAME, two)
            val a = driveDevice("a", drive)
            val b = driveDevice("b", drive)

            repeat(2) { listOf(a, b).forEach { it.syncOk() } }

            assertTrue(listOf(a, b).all { it.db.hasFeed("one") && it.db.hasFeed("two") })
            assertTrue(PreDeltaFiles.isStub(drive.files.values.single { it.name == CLOUD_DB_GZ_NAME }.content))
            // Each is kept, also one that cannot be taken in, which does not hold up the sync.
            val kept = drive.files.values.filter { cloudBackupForm(it.name) == CloudBackupForm.LEGACY }.map { it.content }
            assertEquals(listOfNotNull(third, two).map { it.toList() }, kept.map { it.toList() })
            devices.forEach { it.close() }
            devices.clear()
        }
    }

    private fun TestScope.driveDevice(label: String, drive: DriveEmulator, maxDownloadBytes: Long = 1_000_000L) = SyncDevice(
        label, GoogleDriveStorage(drive.client(), accessTokenProvider = { Result.Ok("tok") }, maxDownloadBytes = maxDownloadBytes),
        clock, backgroundScope, ids,
    ).also { devices += it }

    /** The file a lookup by name finds is never renamed as another copy, even when an older build writes it meanwhile. */
    @Test
    fun aFileWrittenAgainWhileTheOthersAreTakenInKeepsItsNameAndIsMerged() = slowTest {
        val drive = DriveEmulator()
        val main = drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("one")))
        drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("two")))
        val a = driveDevice("a", drive)
        var written = false
        a.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.AFTER_LEGACY_MERGE && !written) {
                written = true
                drive.files.getValue(main).apply {
                    content = PreDeltaFiles.database(PreDeltaFiles.feed("three"))
                    version++
                }
            }
        }

        repeat(2) { a.syncOk() }

        assertTrue(written)
        assertTrue(listOf("one", "two", "three").all { a.db.hasFeed(it) })
        assertEquals(CLOUD_DB_GZ_NAME, drive.files.getValue(main).name)
        assertTrue(PreDeltaFiles.isStub(drive.files.getValue(main).content))
    }

    /** The listing shows a file with a lower id only by the time of the stub: the one merged first is another copy then. */
    @Test
    fun aFileMergedFirstIsTakenInAgainWhenAnotherOneTakesItsPlace() = slowTest {
        val drive = DriveEmulator()
        val low = drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("low")))
        val first = drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("one")))
        drive.hideIdFromListings(low, 1_000)
        val a = driveDevice("a", drive)
        var written = false
        a.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_STUB_UPLOAD && !written) {
                written = true
                drive.hideIdFromListings(low, 0)
                drive.files.getValue(first).apply {
                    content = PreDeltaFiles.database(PreDeltaFiles.feed("newer"))
                    version++
                }
            }
        }

        repeat(2) { a.syncOk() }

        assertTrue(written)
        assertTrue(listOf("low", "one", "newer").all { a.db.hasFeed(it) })
        assertTrue(PreDeltaFiles.isStub(drive.files.getValue(low).content))
        assertEquals(CloudBackupForm.LEGACY, cloudBackupForm(drive.files.getValue(first).name))
    }

    @Test
    fun aCopyThatCannotBeDownloadedNowFailsTheSyncBeforeAnythingIsArchived() = slowTest {
        val drive = DriveEmulator()
        drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("one")))
        val other = drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("two")))
        val a = driveDevice("a", drive)
        drive.failMediaOf = { it == other }

        repeat(2) { assertIs<CloudStorageException>(assertIs<Result.Err>(a.repo.sync()).exception) }

        assertTrue(drive.files.values.none { cloudBackupForm(it.name) != null })
        drive.failMediaOf = { false }
        a.syncOk()
        assertTrue(a.db.hasFeed("two"))
    }

    /** Without the listing nothing tells whether there are other copies, so the stub waits, but the sync itself does not. */
    @Test
    fun aFailedListingOfTheCopiesHoldsUpOnlyTheStub() = slowTest {
        val drive = DriveEmulator()
        val one = drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("one")))
        val original = drive.files.getValue(one).content
        drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("two")))
        val a = driveDevice("a", drive)
        val storage = GoogleDriveStorage(drive.client(), accessTokenProvider = { Result.Ok("tok") })
        a.cloudOverride = {
            object : CloudStorage by storage {
                override suspend fun list(prefix: String) =
                    if (prefix == CLOUD_DB_GZ_NAME) Result.Err(CloudStorageException("listing failed")) else storage.list(prefix)
            }
        }
        a.syncOk()
        assertTrue(a.db.hasFeed("one"))
        assertContentEquals(original, drive.files.getValue(one).content, "the file is left as it is")
        assertTrue(drive.files.values.none { cloudBackupForm(it.name) != null }, "nothing is archived")
        // The rest of the sync went on: another device gets what this one has, though it cannot list the copies either.
        a.db.insertFeed("own", now = 1)
        a.syncOk()
        val b = driveDevice("b", drive)
        b.cloudOverride = a.cloudOverride
        b.syncOk()
        assertTrue(b.db.hasFeed("own"))

        a.cloudOverride = null
        a.syncOk()
        assertTrue(a.db.hasFeed("two"))
        assertTrue(PreDeltaFiles.isStub(drive.files.values.single { it.name == CLOUD_DB_GZ_NAME }.content))
    }

    /** The first full send fails, so the sync ends before the stub, yet may count as having received everything. */
    @Test
    fun aFailedFirstSendCountsAsReceivedOnlyOnceEveryCopyIsTakenIn() = slowTest {
        val drive = DriveEmulator()
        drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("one")))
        drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("two")))
        val a = driveDevice("a", drive)
        val storage = GoogleDriveStorage(drive.client(), accessTokenProvider = { Result.Ok("tok") })
        var listingFails = true
        a.cloudOverride = {
            object : CloudStorage by storage {
                override suspend fun list(prefix: String) =
                    if (listingFails && prefix == CLOUD_DB_GZ_NAME) Result.Err(CloudStorageException("listing failed")) else storage.list(prefix)
                override suspend fun create(path: String, sourcePath: String, reserved: String?): Result<CloudFileMeta> = Result.Err(CloudStorageException("too large"))
            }
        }

        assertIs<CloudStorageException>(assertIs<Result.Err>(a.repo.sync()).exception)
        assertTrue(a.db.hasFeed("one"))
        assertEquals(0, a.repo.completedReceives.value.count, "the other copy may hold anything")

        listingFails = false
        assertIs<CloudStorageException>(assertIs<Result.Err>(a.repo.sync()).exception)
        assertTrue(a.db.hasFeed("two"))
        assertEquals(1, a.repo.completedReceives.value.count)

        // Nothing of it was published, so should this device never sync again, another one must still find both.
        assertEquals(2, drive.files.values.count { it.name == CLOUD_DB_GZ_NAME })
        val b = driveDevice("b", drive)
        b.syncOk()
        assertTrue(b.db.hasFeed("one") && b.db.hasFeed("two"))
    }

    /** What the first base carries is not downloaded again to be renamed after it. */
    @Test
    fun aCopyTakenInBeforeTheFirstBaseIsDownloadedOnce() = slowTest {
        val drive = DriveEmulator()
        drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("one")))
        val two = drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("two")))
        var downloads = 0
        drive.failMediaOf = { if (it == two) downloads++; false }
        val a = driveDevice("a", drive)
        a.syncOk()
        assertEquals(1, downloads)
        assertEquals(CloudBackupForm.LEGACY, cloudBackupForm(drive.files.getValue(two).name))
        assertEquals(1, drive.files.values.count { cloudBackupForm(it.name) == CloudBackupForm.LEGACY })
    }

    /** [cloud], but every upload of a delta fails: a device that merged something and then never gets to send it. */
    private fun failingDeltas(cloud: CloudStorage, alsoList: suspend (String) -> Result<List<CloudFileEntry>> = { cloud.list(it) }) =
        object : CloudStorage by cloud {
            override suspend fun list(prefix: String) = alsoList(prefix)
            override suspend fun create(path: String, sourcePath: String, reserved: String?): Result<CloudFileMeta> =
                if (TransportFileName.parse(cloudFileName(path))?.kind == TransportFileKind.DELTA) {
                    Result.Err(CloudStorageException("offline"))
                } else {
                    cloud.create(path, sourcePath, reserved)
                }
        }

    /** The device that merged an older build's write never syncs again: another one must still find that write. */
    @Test
    fun aWriteOverTheStubStaysInPlaceUntilWhatItHeldIsSent() = slowTest {
        val (cloud, _) = legacyCloud()
        val a = device("a", cloud)
        a.syncOk()
        cloud.put(CLOUD_DB_GZ_PATH, PreDeltaFiles.database(PreDeltaFiles.feed("late")))
        a.cloudOverride = { failingDeltas(cloud) }
        val receives = a.repo.completedReceives.value.count

        assertIs<CloudStorageException>(assertIs<Result.Err>(a.repo.sync()).exception)

        assertTrue(a.db.hasFeed("late"))
        assertEquals(receives + 1, a.repo.completedReceives.value.count, "received everything, though it could not send")
        assertFalse(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)))
        val b = device("b", cloud)
        b.syncOk()
        assertTrue(b.db.hasFeed("late"))
        assertTrue(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)))
    }

    /** As above, when the send ended with rows left because a body kept changing under it. */
    @Test
    fun aWriteOverTheStubStaysInPlaceWhileASendLeavesRowsUnsent() = slowTest {
        val (cloud, _) = legacyCloud()
        val a = device("a", cloud)
        a.syncOk()
        val stop = a.keepChangingABody("lf1")
        cloud.put(CLOUD_DB_GZ_PATH, PreDeltaFiles.database(PreDeltaFiles.feed("late")))
        val receives = a.repo.completedReceives.value.count

        a.syncOk()

        assertTrue(a.db.hasFeed("late") && a.outbox().isNotEmpty())
        assertEquals(receives + 1, a.repo.completedReceives.value.count, "received everything, though it did not send it all")
        assertFalse(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)))
        stop()
        a.syncOk()
        assertTrue(a.outbox().isEmpty())
        assertTrue(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)))
        val b = device("b", cloud)
        b.syncOk()
        assertTrue(b.db.hasFeed("late"))
    }

    /** The first listing of the copies fails, so the first base goes out without what one found only after it holds. */
    @Test
    fun aCopyFoundAfterTheFirstBaseKeepsItsNameUntilWhatItHeldIsSent() = slowTest {
        val drive = DriveEmulator()
        drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("one")))
        val two = drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("two")))
        val a = driveDevice("a", drive)
        val storage = GoogleDriveStorage(drive.client(), accessTokenProvider = { Result.Ok("tok") })
        var listings = 0
        val failing = failingDeltas(storage) {
            if (it == CLOUD_DB_GZ_NAME && listings++ == 0) Result.Err(CloudStorageException("listing failed")) else storage.list(it)
        }
        a.cloudOverride = { failing }

        assertIs<CloudStorageException>(assertIs<Result.Err>(a.repo.sync()).exception)

        assertTrue(a.db.hasFeed("two"))
        assertEquals(CLOUD_DB_GZ_NAME, drive.files.getValue(two).name)
        assertEquals(2, drive.files.values.count { it.name == CLOUD_DB_GZ_NAME })
        val b = driveDevice("b", drive)
        b.syncOk()
        assertTrue(b.db.hasFeed("one") && b.db.hasFeed("two"))
    }

    /** A file found unmerged only after the send may hold anything, so the cache cleanup must wait for the next sync. */
    @Test
    fun aSyncThatFindsAnUnmergedFileAfterItsSendDoesNotCountAsReceived() = slowTest {
        for (case in listOf("a new copy", "the main file", "the listing fails")) {
            val drive = DriveEmulator()
            val main = drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("one")))
            val a = driveDevice("a", drive)
            val storage = GoogleDriveStorage(drive.client(), accessTokenProvider = { Result.Ok("tok") })
            var received = false
            a.cloudOverride = {
                object : CloudStorage by storage {
                    override suspend fun list(prefix: String) =
                        if (received && case == "the listing fails" && prefix == CLOUD_DB_GZ_NAME) {
                            Result.Err(CloudStorageException("listing failed"))
                        } else {
                            storage.list(prefix)
                        }
                }
            }
            a.repo.testHook = { point, _ ->
                if (point == SyncHookPoint.AFTER_RECEIVE && !received) {
                    received = true
                    when (case) {
                        "a new copy" -> drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("two")))
                        "the main file" -> drive.files.getValue(main).apply {
                            content = PreDeltaFiles.database(PreDeltaFiles.feed("two"))
                            version++
                        }
                    }
                }
            }

            a.syncOk()
            assertTrue(received)
            assertEquals(0, a.repo.completedReceives.value.count, case)

            a.cloudOverride = null
            a.syncOk()
            assertEquals(1, a.repo.completedReceives.value.count, case)
            assertEquals(case != "the listing fails", a.db.hasFeed("two"), case)
        }
    }

    /** The removal ends before the stub's revision check would have found the main file written again. */
    @Test
    fun aRemovalThatEndsBeforeCheckingTheMainFileDoesNotCountAsReceived() = slowTest {
        for (case in listOf("the archive fails", "the stub cannot be prepared", "the stub's upload fails")) {
            val (cloud, _) = legacyCloud()
            val a = device("a-$case", cloud)
            var written = false
            a.repo.testHook = { point, _ ->
                if (point == SyncHookPoint.AFTER_RECEIVE && !written) {
                    written = true
                    cloud.put(CLOUD_DB_GZ_PATH, PreDeltaFiles.database(PreDeltaFiles.feed("again")))
                }
            }
            a.cloudOverride = {
                object : CloudStorage by cloud {
                    override suspend fun create(path: String, sourcePath: String, reserved: String?): Result<CloudFileMeta> =
                        if (case == "the archive fails" && cloudBackupForm(cloudFileName(path)) != null) {
                            Result.Err(CloudStorageException("offline"))
                        } else {
                            cloud.create(path, sourcePath, reserved)
                        }

                    override suspend fun upload(path: String, sourcePath: String, expectedRev: String?): Result<CloudFileMeta> =
                        if (case == "the stub's upload fails" && path == CLOUD_DB_GZ_PATH) {
                            Result.Err(CloudStorageException("offline"))
                        } else {
                            cloud.upload(path, sourcePath, expectedRev)
                        }
                }
            }
            if (case == "the stub cannot be prepared") a.breakStubPreparation()

            assertIs<CloudStorageException>(assertIs<Result.Err>(a.repo.sync()).exception)
            assertTrue(written)
            assertEquals(0, a.repo.completedReceives.value.count, case)

            a.cloudOverride = null
            a.syncOk()
            assertTrue(a.db.hasFeed("again"))
            assertEquals(1, a.repo.completedReceives.value.count, case)
        }
    }

    /** A copy written after the others were taken in, and before they are renamed, is merged by the next sync first. */
    @Test
    fun aCopyWrittenBeforeTheRenamesIsMergedByTheNextSync() = slowTest {
        val drive = DriveEmulator()
        val one = drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("one")))
        val two = drive.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.database(PreDeltaFiles.feed("two")))
        val a = driveDevice("a", drive)
        var written = false
        a.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.AFTER_RECEIVE && !written) {
                written = true
                drive.files.getValue(two).apply {
                    content = PreDeltaFiles.database(PreDeltaFiles.feed("newer"))
                    version++
                }
            }
        }

        a.syncOk()
        assertTrue(written)
        assertEquals(CLOUD_DB_GZ_NAME, drive.files.getValue(two).name)
        assertFalse(PreDeltaFiles.isStub(drive.files.getValue(one).content))
        a.syncOk()

        assertTrue(a.db.hasFeed("newer"))
        assertEquals(CloudBackupForm.LEGACY, cloudBackupForm(drive.files.getValue(two).name))
        assertTrue(PreDeltaFiles.isStub(drive.files.getValue(one).content))
    }

    /** Another device creates the pointer while this one's first full send is failing. */
    @Test
    fun aFailedFirstSendDoesNotCountAsReceivedOnceAnotherDeviceHasSent() = slowTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val b = device("b", cloud)
        b.db.insertFeed("fromB")
        a.cloudOverride = {
            object : CloudStorage by cloud {
                override suspend fun create(path: String, sourcePath: String, reserved: String?): Result<CloudFileMeta> {
                    b.syncOk()
                    return Result.Err(CloudStorageException("offline"))
                }
            }
        }
        assertIs<CloudStorageException>(assertIs<Result.Err>(a.repo.sync()).exception)
        assertEquals(0, a.repo.completedReceives.value.count)

        a.cloudOverride = null
        a.syncOk()
        assertTrue(a.db.hasFeed("fromB"))
        assertEquals(1, a.repo.completedReceives.value.count)
    }

    /** The stub must land on the unusable file although the lookup by name still shows the renamed one. */
    @Test
    fun aResetOnGoogleDriveReplacesAnUnusableCopyThatALaggingListingHides() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice("a", drive)
        a.db.insertFeed("f1")
        a.syncOk()
        drive.put(CLOUD_DB_GZ_NAME, ByteArray(1_000_001))
        val corrupt = drive.put(CLOUD_DB_GZ_NAME, byteArrayOf(4, 5))

        drive.renamesLag = true
        a.resetOk()

        assertTrue(PreDeltaFiles.isStub(drive.files.getValue(corrupt).content))
        assertEquals(1, drive.files.values.count { it.content.contentEquals(byteArrayOf(4, 5)) }, "archived once")
        drive.renamesLag = false
        a.syncOk()
    }

    /** Another device took the file in and renamed it; this one, which had merged it, must not write its stub into it. */
    @Test
    fun aStubIsNotWrittenIntoAFileRenamedMeanwhileThatTheListingStillShows() = slowTest {
        val drive = DriveEmulator()
        val content = PreDeltaFiles.database(PreDeltaFiles.feed("one"))
        val file = drive.put(CLOUD_DB_GZ_NAME, content)
        val a = driveDevice("a", drive)
        val other = GoogleDriveStorage(drive.client(), accessTokenProvider = { Result.Ok("tok") })
        var renamed = false
        a.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_STUB_UPLOAD && !renamed) {
                renamed = true
                drive.renamesLag = true
                assertIs<Result.Ok<Unit>>(other.rename(CLOUD_DB_GZ_PATH, "/keryx-20260811-103000-1.db.gz.bak", "$file:${drive.files.getValue(file).version}"))
            }
        }

        a.repo.sync()

        assertTrue(renamed)
        assertContentEquals(content, drive.files.getValue(file).content)
        drive.renamesLag = false
        a.syncOk()
        assertTrue(a.db.hasFeed("one"))
    }

    // ---- An older build reading the stub ----

    @Test
    fun anOlderBuildsMergeRefusesTheStubBeforeTouchingItsDatabase() {
        val (file, driver, db) = fileDb()
        val stub = SyncFiles.gunzip(PreDeltaFiles.stub())
        try {
            db.insertFeed("mine", now = 1)
            val before = file.readBytes()
            // The pre-delta merge path, as an older build (local schema 2) runs it on what it downloads.
            for (oldVersion in listOf(2L, KeryxDatabase.Schema.version)) {
                val e = assertFailsWith<SchemaVersionException> {
                    DatabaseMerger.merge(file.absolutePath, stub.absolutePath, oldVersion, MergeSql.all)
                }
                assertEquals(1000L, e.cloudVersion)
            }
            assertContentEquals(before, file.readBytes(), "the local database is untouched")
            assertFalse(File("${file.absolutePath}-journal").exists())
        } finally {
            driver.close()
            stub.delete()
            file.delete()
        }
    }
}
