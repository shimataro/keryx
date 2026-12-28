package works.merc.keryx.app.platform

import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import works.merc.keryx.app.core.LEGACY_STUB_USER_VERSION
import works.merc.keryx.app.core.SchemaVersionException
import works.merc.keryx.app.domain.BaseCoverage
import works.merc.keryx.app.domain.CoverageState
import works.merc.keryx.app.domain.CoveredName
import works.merc.keryx.app.domain.DeltaExportSql
import works.merc.keryx.app.domain.HiddenArticleSql
import works.merc.keryx.app.domain.MergeSchema
import works.merc.keryx.app.domain.ReduceSql
import works.merc.keryx.app.domain.SeenCopy
import works.merc.keryx.app.domain.ServerSeen
import works.merc.keryx.app.domain.SqliteFailureCategory
import works.merc.keryx.app.domain.SyncValidationSql
import works.merc.keryx.app.domain.TableSpec
import works.merc.keryx.app.domain.TransportChain
import works.merc.keryx.app.domain.TransportFileKind
import works.merc.keryx.app.domain.TransportFileName
import works.merc.keryx.app.domain.TransportMeta
import works.merc.keryx.app.domain.TransportSchema
import works.merc.keryx.app.domain.VectorHead

/** How [TransportConnections.open] opens a file. */
enum class TransportOpenMode {
    /** Read-only; the file must exist. */
    READ_ONLY,

    /** Read-write; the file must exist. */
    READ_WRITE,

    /** Read-write, creating the file when it does not exist. */
    CREATE,
}

/**
 * One dedicated SQLite connection to a transport (or downloaded pre-delta) file — outside the app's
 * SQLDelight driver, for the same reason as [DatabaseMerger]: an `ATTACH` and a transaction must stay
 * on one connection.
 */
interface TransportConnection : AutoCloseable {
    /** Runs one statement, discarding any rows. */
    fun exec(sql: String)

    /** Every row of [sql], each column as text (`null` for SQL NULL). */
    fun queryRows(sql: String): List<List<String?>>

    /** Runs [block] in a transaction: committed when it returns, rolled back when it throws. */
    fun <T> transaction(block: () -> T): T
}

/**
 * Per-platform connections for [TransportFiles]: JDBC on desktop, requery's `SQLiteDatabase` on
 * Android, [RawSqliteConnection] on Apple — the same per-platform connection code as
 * [DatabaseMerger].
 */
expect object TransportConnections {
    /** Opens [path] in [mode]. Throws the platform's SQLite exception on failure. */
    fun open(path: String, mode: TransportOpenMode): TransportConnection

    /**
     * The category of the SQLite failure behind [failure] (searching its cause chain), or `null` when
     * none is found.
     */
    fun failureCategory(failure: Throwable): SqliteFailureCategory?
}

/** What a downloaded file is validated as. */
sealed interface ValidationTarget {
    /** A delta or base, named [name] (which already passed [TransportFileName.parse]). */
    data class Transport(val name: TransportFileName) : ValidationTarget

    /** A pre-delta full database, for a build whose local schema is [localSchemaVersion]. */
    data class PreDelta(val localSchemaVersion: Long) : ValidationTarget
}

/**
 * The verdict of [TransportFiles.validate]. Mapped by the caller: [Corrupt] →
 * `CloudDataIncompatibleException`, [Undetermined] → a transient failure (never a reset), [TooNew] →
 * `SchemaVersionException`.
 */
sealed interface TransportValidation {
    data object Valid : TransportValidation

    /** The file is unusable; [reason] is for the log. */
    data class Corrupt(val reason: String) : TransportValidation

    /** The check could not be completed or this build has no expectation for the file's version. */
    data class Undetermined(val reason: String) : TransportValidation

    /** The file's `user_version` is newer than this build understands. */
    data class TooNew(val version: Long) : TransportValidation
}

/**
 * Validation, creation and folding of transport files — see "Validating Cloud Files", "Receiving"
 * and "Bases and Garbage Collection" in `docs/sync-architecture.md`. The SQL lives in
 * [SyncValidationSql] / [ReduceSql]; only the connection is per platform ([TransportConnections]).
 */
object TransportFiles {

    /**
     * Runs "Validating Cloud Files" checks 4–9 on the file at [path] (checks 1–3, the name, the
     * download and the gzip/header/hash, are the caller's). Read-only, except that an older
     * transport file is migrated up in place (check 6) — a pre-delta database is checked against its
     * own version's expectation and migrated later, by [DatabaseMerger.merge].
     *
     * Never throws for a SQL failure: a corrupt or not-a-database file is [TransportValidation.Corrupt],
     * any other failure (the file cannot be opened, I/O) is [TransportValidation.Undetermined].
     */
    fun validate(path: String, target: ValidationTarget): TransportValidation =
        try {
            validateUnchecked(path, target)
        } catch (e: Exception) {
            when (TransportConnections.failureCategory(e)) {
                SqliteFailureCategory.CORRUPT -> TransportValidation.Corrupt("SQLite reports the file corrupt: ${e.message}")
                else -> TransportValidation.Undetermined("validation failed: ${e.message}")
            }
        }

    private fun validateUnchecked(path: String, target: ValidationTarget): TransportValidation {
        val version = TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { it.userVersion() }
        // Check 4.
        val supported = when (target) {
            is ValidationTarget.Transport -> TransportSchema.VERSION
            is ValidationTarget.PreDelta -> target.localSchemaVersion
        }
        if (version > supported) return TransportValidation.TooNew(version)
        val expected = when (target) {
            is ValidationTarget.Transport -> TransportSchema.EXPECTED_TABLES[version]
            is ValidationTarget.PreDelta -> MergeSchema.EXPECTED_TABLES[version]
        } ?: return TransportValidation.Undetermined("no expectation registered for version $version")

        // Check 5. A transport file must match exactly; a pre-delta database also holds device-local columns.
        TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { connection ->
            SyncValidationSql.columnsProblem(
                expected,
                connection.columnsOf(expected),
                rejectExtra = target is ValidationTarget.Transport,
            )
        }?.let { return TransportValidation.Corrupt(it) }

        // Check 6.
        val tables = if (target is ValidationTarget.Transport && version < TransportSchema.VERSION) {
            val migrations = TransportSchema.migrationPath(version)
                ?: return TransportValidation.Undetermined("no transport migration from version $version")
            migrate(path, migrations)?.let { return it }
            TransportSchema.EXPECTED_TABLES.getValue(TransportSchema.VERSION)
        } else {
            expected
        }

        return TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { connection ->
            checkValues(connection, tables, target)
        }
    }

    private fun migrate(path: String, migrations: List<TransportSchema.Migration>): TransportValidation? =
        try {
            TransportConnections.open(path, TransportOpenMode.READ_WRITE).use { connection ->
                migrate(connection, migrations)
            }
            null
        } catch (e: Exception) {
            when (TransportConnections.failureCategory(e)) {
                SqliteFailureCategory.CORRUPT, SqliteFailureCategory.CONSTRAINT, SqliteFailureCategory.STATEMENT_ERROR ->
                    TransportValidation.Corrupt("migration failed: ${e.message}")
                else -> TransportValidation.Undetermined("migration failed: ${e.message}")
            }
        }

    private fun migrate(connection: TransportConnection, migrations: List<TransportSchema.Migration>) = connection.transaction {
        for (migration in migrations) {
            migration.statements.forEach(connection::exec)
            connection.exec("PRAGMA user_version = ${migration.to}")
        }
        TransportBodyNames.nameMissing(connection)
    }

    /** Checks 7–9 on an up-to-date file. */
    private fun checkValues(connection: TransportConnection, tables: List<TableSpec>, target: ValidationTarget): TransportValidation {
        // Check 7.
        for (table in tables) {
            val column = connection.queryRows(SyncValidationSql.typeViolationQuery(table)).firstOrNull()?.firstOrNull()
            if (column != null) return TransportValidation.Corrupt("${table.name}.$column holds a value of the wrong type or range")
        }
        if (target is ValidationTarget.Transport && connection.queryRows(SyncValidationSql.bodyNameViolationQuery).isNotEmpty()) {
            return TransportValidation.Corrupt("articles holds a body that is not the one it names")
        }
        // Check 8.
        if (target is ValidationTarget.Transport) {
            val meta = connection.queryRows("SELECT key, value FROM ks_meta").associate { it[0].orEmpty() to it[1].orEmpty() }
            SyncValidationSql.metaProblem(meta, target.name)?.let { return TransportValidation.Corrupt(it) }
            val state = readState(connection, "main")
            val format = meta[TransportSchema.MetaKeys.FORMAT]?.toLongOrNull() ?: 0L
            SyncValidationSql.coverageProblem(target.name, format, state)?.let { return TransportValidation.Corrupt(it) }
            val packs = connection.queryRows("SELECT DISTINCT pack FROM body_locations").map { it.single().orEmpty() }
            SyncValidationSql.partsProblem(target.name, connection.partNames(), packs)?.let { return TransportValidation.Corrupt(it) }
            if (connection.queryRows(SyncValidationSql.pieceViolationQuery("body_locations")).isNotEmpty()) {
                return TransportValidation.Corrupt("body_locations holds a piece beyond its count")
            }
            // A segment's articles refer to feeds of the base that names it, so check 9 is made when it is merged.
            if (target.name.kind == TransportFileKind.SEGMENT) {
                val filled = SyncValidationSql.segmentRowChecks.firstOrNull { (_, query) -> connection.queryRows(query).isNotEmpty() }
                return filled?.let { TransportValidation.Corrupt("a segment carries ${it.first} rows") } ?: TransportValidation.Valid
            }
        }
        // Check 9.
        val closureChecks = when (target) {
            is ValidationTarget.Transport -> SyncValidationSql.transportClosureChecks
            is ValidationTarget.PreDelta -> SyncValidationSql.closureChecks
        }
        for (check in closureChecks) {
            if (connection.queryRows(check.query).isNotEmpty()) {
                return TransportValidation.Corrupt("dangling reference: ${check.description}")
            }
        }
        return TransportValidation.Valid
    }

    /**
     * Creates an empty transport file of [TransportSchema.VERSION] at [path] carrying [meta]
     * (replacing whatever was there), e.g. the accumulator of a fold.
     */
    fun createEmpty(path: String, meta: TransportMeta) {
        FileIO.delete(path)
        FileIO.delete("$path-journal")
        TransportConnections.open(path, TransportOpenMode.CREATE).use { connection ->
            connection.transaction {
                TransportSchema.ddl.forEach(connection::exec)
                for ((key, value) in meta.rows) {
                    // Keys are constants; values are validated ids and decimals (TransportMeta's init).
                    connection.exec("INSERT INTO ks_meta (key, value) VALUES ('$key', '$value')")
                }
                connection.exec("PRAGMA user_version = ${TransportSchema.VERSION}")
            }
        }
    }

    /**
     * Folds the validated transport file at [inputPath], named [inputName], into the accumulator at
     * [accumulatorPath] ([ReduceSql]) in one transaction: the synced rows, and with [coverage] the coverage — a delta
     * adds its own name to `ks_covered` (without [extendVector], by one upsert of that name alone, leaving the rest of
     * the coverage untouched); a base's chained vector, names, `ks_seen` copies and checkpoints are combined
     * with the accumulator's ([CoverageState.combine]) and its heads recorded as checkpoints (every input base of a
     * fold is one its listing shows).
     *
     * @param extendVector whether to extend the vector over the covered deltas right away
     * ([CoverageState.extendImmediately]). A new base passes `false` and calls [finalizeBase] once every input is
     * folded, which extends it only over deltas old enough to be implied.
     * @param coverage whether the accumulator's coverage is kept: `true` for a base being built; a receive's
     * accumulator, whose coverage is never read, passes `false`, and so may fold a base migrated from transport
     * version 3.
     * @throws IllegalStateException when either file is not of [TransportSchema.VERSION] (an input
     * must have been validated, and so migrated, first), or — with [coverage] — when the input is a base migrated from
     * an earlier version (its vector has no chain, so a current base cannot vouch for what it folded).
     */
    fun fold(
        accumulatorPath: String,
        inputPath: String,
        inputName: TransportFileName,
        extendVector: Boolean = true,
        coverage: Boolean = true,
    ) {
        TransportConnections.open(accumulatorPath, TransportOpenMode.READ_WRITE).use { connection ->
            check(connection.userVersion() == TransportSchema.VERSION) { "The accumulator is not a current transport file" }
            // ATTACH must run outside a transaction.
            connection.exec("ATTACH DATABASE '${inputPath.replace("'", "''")}' AS src")
            try {
                val inputVersion = connection.queryRows("PRAGMA src.user_version").firstOrNull()?.firstOrNull()?.toLongOrNull()
                check(inputVersion == TransportSchema.VERSION) { "The input is not a current transport file" }
                if (coverage && inputName.kind == TransportFileKind.BASE) {
                    val format = connection.metaValue("src", TransportSchema.MetaKeys.FORMAT)?.toLongOrNull()
                    check(format == TransportSchema.VERSION) {
                        "A base written in transport format $format has no chained vector and cannot be folded into a current base"
                    }
                }
                connection.transaction {
                    ReduceSql.all.forEach(connection::exec)
                    if (coverage && inputName.kind == TransportFileKind.DELTA && !extendVector) {
                        coverDelta(connection, inputName)
                    } else if (coverage) {
                        var state = readState(connection, "main")
                        when (inputName.kind) {
                            TransportFileKind.DELTA -> {
                                val createdAt = connection.metaValue("src", TransportSchema.MetaKeys.CREATED_AT)?.toLongOrNull()
                                val added = CoveredName(createdAt, fork = false)
                                state = state.copy(
                                    covered = state.covered + (
                                        inputName.fileName to (state.covered[inputName.fileName]?.let { CoverageState.unionOf(it, added) } ?: added)
                                        ),
                                )
                            }
                            // A segment covers nothing itself: the base naming it does.
                            TransportFileKind.SEGMENT -> Unit
                            TransportFileKind.BASE -> {
                                val input = readState(connection, "src")
                                state = state.combine(input)
                                state = state.copy(
                                    checkpoints = state.checkpoints + input.heads.values.filter { it.chain != TransportChain.UNKNOWN },
                                )
                            }
                        }
                        if (extendVector) state = state.extendImmediately()
                        writeState(connection, state)
                    }
                }
            } finally {
                runCatching { connection.exec("DETACH DATABASE src") }
            }
        }
    }

    /**
     * Notes in the receive's fold at [accumulatorPath] which exposed articles one of the files folded into it,
     * [inputPaths], holds whole ([HiddenArticleSql.HELD]). Run once the last file is folded in; the fold is then no
     * longer a transport file to upload.
     */
    fun recordHeld(accumulatorPath: String, inputPaths: List<String>) {
        TransportConnections.open(accumulatorPath, TransportOpenMode.READ_WRITE).use { connection ->
            HiddenArticleSql.prepareHeldStatements.forEach(connection::exec)
            for (path in inputPaths) {
                val left = connection.queryRows(HiddenArticleSql.notHeldCount).single().single()?.toLongOrNull()
                if (left == 0L) return
                // ATTACH must run outside a transaction.
                connection.exec("ATTACH DATABASE '${path.replace("'", "''")}' AS src")
                try {
                    HiddenArticleSql.holdStatements.forEach(connection::exec)
                } finally {
                    runCatching { connection.exec("DETACH DATABASE src") }
                }
            }
        }
    }

    /**
     * Completes a base folded with `extendVector = false`, in one transaction on one connection ([CoverageState.finalize]):
     *
     * - each device's chain is extended over the covered deltas that continue it without a gap, **counting only
     *   deltas created at or before the impliable cutoff** — `KS_DELTA_GRACE_MS` before the base's own
     *   `ks_meta.created_at`, exactly [BaseCoverage.vectorCutoff] — by `ks_covered.created_at` (an
     *   unknown time never counts) **and**, for a delta the fold's listing showed, by its server-side
     *   modification time in [serverModified] (an unknown one never counts); see "Bases and Garbage Collection".
     *   Each copy taken goes to `ks_seen` with the chain after it and leaves `ks_covered` — unless another copy of its
     *   `(device, seq)` is named there too (a cloned database): those stay named;
     * - every other covered name at a `seq` its device's head reaches is marked a fork, kept for good, so a copy the
     *   chain does not name is never implied ([BaseCoverage.covers]); a covered name the fold's listing did not show
     *   (one an input base named, since deleted) is judged by the device-time rules alone, as a reader judges an
     *   unlisted delta ([ServerSeen.Unlisted]);
     * - `ks_seen` keeps only the names the fold's listing showed, and the checkpoints only the heads of the bases it
     *   showed ([listedHeads]; `null` keeps them all);
     * - the bodies of articles hidden long enough before the base's creation time are dropped ([dropHiddenBodies]);
     * - tables a platform's connection adds to a file it opens for writing (requery's
     *   `android_metadata`) are dropped, as [DeltaExporter] does.
     *
     * The impliable cutoff is read from the base's own `ks_meta.created_at`, which a fold sets to the earlier of the
     * server's time of the listing it folded from ([works.merc.keryx.app.domain.listingServerNow]) and the folding
     * device's clock — so the writer compares the same times a reader later compares with
     * [BaseCoverage.vectorCutoff]. With that clock not behind, these are server times; a clock running behind only
     * dates the base earlier, which makes its vector imply less, never more.
     *
     * The file is complete afterwards: hash it as it is and never open it for writing again (on
     * Android that would add `android_metadata` back and change its bytes).
     *
     * @param serverModified per delta file name the fold's listing showed, that delta's server-side modification
     * time ([ServerSeen.ofCopies]: the latest of its copies', `null` when any copy's is unknown). A name present with
     * `null` is listed with an unknown time; a name absent is not listed.
     * @param listedHeads every head (`ks_vector` row) of every base the fold's listing showed.
     */
    fun finalizeBase(path: String, serverModified: Map<String, Long?>, listedHeads: Set<VectorHead>? = null) {
        var createdAt = 0L
        TransportConnections.open(path, TransportOpenMode.READ_WRITE).use { connection ->
            check(connection.userVersion() == TransportSchema.VERSION) { "The base is not a current transport file" }
            connection.transaction {
                createdAt = checkNotNull(connection.createdAt()) { "The base has no creation time" }
                writeState(connection, readState(connection, "main").finalize(createdAt, serverModified, listedHeads))
            }
        }
        dropHiddenBodies(path, HiddenArticleSql.cutoff(createdAt))
    }

    /**
     * Drops the bodies of the articles of the new base at [path] hidden since [cutoff] or before
     * ([HiddenArticleSql.bodyLeftOut]; [HiddenArticleSql.ALL] for every hidden one) and, if there were any, rewrites the
     * file without the space they took. The last write to the file, and [finalizeBase]'s last step; only a base that is
     * still too large is given to it again.
     */
    fun dropHiddenBodies(path: String, cutoff: Long) {
        val compacted = "$path.compact"
        var stripped = false
        TransportConnections.open(path, TransportOpenMode.READ_WRITE).use { connection ->
            connection.transaction {
                stripped = (connection.queryRows(HiddenArticleSql.strippableCount(cutoff)).firstOrNull()?.firstOrNull()?.toLongOrNull() ?: 0L) > 0L
                if (stripped) connection.exec(HiddenArticleSql.stripStatement(cutoff))
                DeltaExportSql.platformCleanupStatements.forEach(connection::exec)
            }
            // Into a new file, not in place: an in-place VACUUM builds its copy in memory on Android (SQLITE_TEMP_STORE).
            if (stripped) {
                FileIO.delete(compacted)
                FileIO.delete("$compacted-journal")
                connection.exec(DeltaExportSql.vacuumInto(compacted))
            }
        }
        if (stripped) SystemFileSystem.atomicMove(Path(compacted), Path(path))
    }

    /**
     * The coverage and creation time of the validated transport file at [path], named [name]. Read-only.
     */
    fun readCoverage(path: String, name: TransportFileName): BaseCoverage =
        TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { connection ->
            val createdAt = connection.createdAt() ?: 0L
            val state = readState(connection, "main")
            BaseCoverage(
                name = name.fileName,
                vector = state.heads.mapValues { it.value.seq },
                chains = state.heads.mapValues { it.value.chain },
                covered = state.covered.mapValues { it.value.createdAt },
                forks = state.covered.filterValues { it.fork }.keys,
                seen = state.seen,
                checkpoints = state.checkpoints,
                createdAt = createdAt,
                format = connection.metaValue("main", TransportSchema.MetaKeys.FORMAT)?.toLongOrNull(),
            )
        }

    /** The segments the base at [path] names, in name order. */
    fun segments(path: String): List<TransportFileName> =
        TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { it.partNames() }
            .map { checkNotNull(TransportFileName.parseSegment(it)) { "Malformed segment name" } }

    /** The ids of the feeds in the file at [path]. */
    fun feedIds(path: String): Set<String> = ids(path, "SELECT id FROM feeds")

    /** The ids of the feeds the articles in the file at [path] are of. */
    fun articleFeeds(path: String): Set<String> = ids(path, "SELECT DISTINCT feed_id FROM articles")

    private fun ids(path: String, query: String): Set<String> =
        TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { connection ->
            connection.queryRows(query).mapTo(mutableSetOf()) { it.single().orEmpty() }
        }

    private fun TransportConnection.partNames(): List<String> =
        queryRows("SELECT name FROM ks_part ORDER BY name").map { it.single().orEmpty() }

    /** The coverage tables of the file attached as [schema] (`main` or `src`), of [TransportSchema.VERSION]. */
    private fun readState(connection: TransportConnection, schema: String): CoverageState {
        val heads = connection.queryRows("SELECT device, seq, chain FROM $schema.ks_vector").associate { row ->
            val device = row[0].orEmpty()
            device to VectorHead(device, row[1]?.toLongOrNull() ?: 0L, row[2].orEmpty())
        }
        val covered = connection.queryRows("SELECT name, created_at, fork FROM $schema.ks_covered").associate { row ->
            row[0].orEmpty() to CoveredName(row[1]?.toLongOrNull(), row[2] == "1")
        }
        val seen = connection.queryRows("SELECT device, seq, name, chain FROM $schema.ks_seen").mapTo(mutableSetOf()) { row ->
            SeenCopy(row[0].orEmpty(), row[1]?.toLongOrNull() ?: 0L, row[2].orEmpty(), row[3].orEmpty())
        }
        val checkpoints = connection.queryRows("SELECT device, seq, chain FROM $schema.ks_checkpoint").mapTo(mutableSetOf()) { row ->
            VectorHead(row[0].orEmpty(), row[1]?.toLongOrNull() ?: 0L, row[2].orEmpty())
        }
        return CoverageState(heads, covered, seen, checkpoints)
    }

    /**
     * Adds the delta attached as `src`, named [inputName], to `main.ks_covered` with one upsert — what
     * [CoverageState.unionOf] does with a non-fork value: the earliest known creation time (unknown only when both are),
     * the fork flag kept. The other coverage tables are left as they are, so folding n deltas costs n upserts rather
     * than rewriting the whole coverage n times.
     */
    private fun coverDelta(connection: TransportConnection, inputName: TransportFileName) {
        val name = inputName.fileName
        check(TransportFileName.parse(name)?.kind == TransportFileKind.DELTA) { "Malformed delta name in coverage" }
        val createdAt = connection.metaValue("src", TransportSchema.MetaKeys.CREATED_AT)?.toLongOrNull()
        // A parsed name: lowercase hex, digits, '-' and '.' only; the creation time is a Long or NULL.
        connection.exec(
            "INSERT INTO main.ks_covered (name, created_at, fork) VALUES ('$name', ${createdAt ?: "NULL"}, 0) " +
                "ON CONFLICT(name) DO UPDATE SET " +
                "created_at = COALESCE(MIN(created_at, excluded.created_at), created_at, excluded.created_at)",
        )
    }

    /**
     * Replaces `main`'s coverage tables by [state]. Every value is checked before it is embedded in SQL: devices are
     * sync ids, names parse as delta names, chains are 64 hex digits (or, in `ks_vector` only, unknown).
     */
    private fun writeState(connection: TransportConnection, state: CoverageState) {
        fun device(value: String): String = value.also { check(TransportFileName.isSyncId(it)) { "Malformed device in coverage" } }
        fun name(value: String): String = value.also {
            check(TransportFileName.parse(it)?.kind == TransportFileKind.DELTA) { "Malformed delta name in coverage" }
        }
        fun chain(value: String, unknownAllowed: Boolean = false): String = value.also {
            check(TransportChain.isChain(it) || (unknownAllowed && it == TransportChain.UNKNOWN)) { "Malformed chain in coverage" }
        }
        listOf("ks_vector", "ks_covered", "ks_seen", "ks_checkpoint").forEach { connection.exec("DELETE FROM main.$it") }
        for (head in state.heads.values) {
            connection.exec(
                "INSERT INTO main.ks_vector (device, seq, chain) VALUES " +
                    "('${device(head.device)}', ${head.seq}, '${chain(head.chain, unknownAllowed = true)}')",
            )
        }
        for ((covered, value) in state.covered) {
            connection.exec(
                "INSERT INTO main.ks_covered (name, created_at, fork) VALUES " +
                    "('${name(covered)}', ${value.createdAt ?: "NULL"}, ${if (value.fork) 1 else 0})",
            )
        }
        for (copy in state.seen) {
            connection.exec(
                "INSERT INTO main.ks_seen (device, seq, name, chain) VALUES " +
                    "('${device(copy.device)}', ${copy.seq}, '${name(copy.name)}', '${chain(copy.chain)}')",
            )
        }
        for (head in state.checkpoints) {
            connection.exec(
                "INSERT INTO main.ks_checkpoint (device, seq, chain) VALUES " +
                    "('${device(head.device)}', ${head.seq}, '${chain(head.chain)}')",
            )
        }
    }

    private fun TransportConnection.metaValue(schema: String, key: String): String? =
        queryRows("SELECT value FROM $schema.ks_meta WHERE key = '$key'").firstOrNull()?.firstOrNull()

    /**
     * Brings the transport file at [path] to [TransportSchema.VERSION] before [DatabaseMerger.mergeTransport]
     * attaches it: a newer file throws [SchemaVersionException], an older one is migrated in place
     * ([TransportSchema.migrationPath]; the platform's SQLite exception propagates on failure, and an
     * older version with no migration path is an [IllegalStateException] — unclassified, so never
     * answered with a reset). Touches only that file.
     */
    fun prepareForMerge(path: String) {
        val version = TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { it.userVersion() }
        if (version > TransportSchema.VERSION) {
            throw SchemaVersionException(localVersion = TransportSchema.VERSION, cloudVersion = version)
        }
        if (version == TransportSchema.VERSION) return
        val migrations = checkNotNull(TransportSchema.migrationPath(version)) { "No transport migration from version $version" }
        TransportConnections.open(path, TransportOpenMode.READ_WRITE).use { connection ->
            migrate(connection, migrations)
        }
    }

    /**
     * Whether the transport file at [path] has exactly the tables' columns of [TransportSchema.VERSION]
     * (every expected column, none beyond them — validation's check 5 for a transport file) —
     * [DatabaseMerger.mergeTransport]'s schema check for the ambiguous `SQLITE_ERROR` case. `null`
     * when the inspection itself fails (undetermined, never a reset).
     */
    fun schemaMatches(path: String): Boolean? = try {
        val expected = TransportSchema.EXPECTED_TABLES.getValue(TransportSchema.VERSION)
        TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { connection ->
            SyncValidationSql.columnsProblem(expected, connection.columnsOf(expected), rejectExtra = true) == null
        }
    } catch (_: Exception) {
        null
    }

    private fun TransportConnection.createdAt(): Long? =
        queryRows("SELECT value FROM ks_meta WHERE key = '${TransportSchema.MetaKeys.CREATED_AT}'").firstOrNull()?.firstOrNull()?.toLongOrNull()

    /**
     * Whether the file at [path] is the pre-delta stub: `user_version` [LEGACY_STUB_USER_VERSION] and no
     * tables (a platform's own `android_metadata` aside). Read-only. `false` when SQLite reports the
     * file corrupt or not a database ([SqliteFailureCategory.CORRUPT]) — the caller's validation then
     * classifies it. Any other failure — the file cannot be opened or read (a missing file, I/O) — is
     * local, not the file's content, and is thrown: folded into `false`, it would take the stub for a
     * database to archive or validate.
     */
    fun isLegacyStub(path: String): Boolean = try {
        TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { connection ->
            connection.userVersion() == LEGACY_STUB_USER_VERSION &&
                connection.queryRows(
                    "SELECT COUNT(*) FROM sqlite_master WHERE name <> 'android_metadata'",
                ).firstOrNull()?.firstOrNull()?.toLongOrNull() == 0L
        }
    } catch (e: Exception) {
        if (TransportConnections.failureCategory(e) == SqliteFailureCategory.CORRUPT) false else throw e
    }

    /**
     * Creates the pre-delta stub at [path] (replacing whatever was there): an empty SQLite database
     * whose `user_version` is [LEGACY_STUB_USER_VERSION], which an older build rejects before writing.
     */
    fun createLegacyStub(path: String) {
        FileIO.delete(path)
        FileIO.delete("$path-journal")
        TransportConnections.open(path, TransportOpenMode.CREATE).use { connection ->
            connection.exec("PRAGMA user_version = $LEGACY_STUB_USER_VERSION")
            DeltaExportSql.platformCleanupStatements.forEach(connection::exec)
        }
    }

    private fun TransportConnection.userVersion(): Long =
        queryRows("PRAGMA user_version").firstOrNull()?.firstOrNull()?.toLongOrNull() ?: 0L

    private fun TransportConnection.columnsOf(tables: List<TableSpec>): Map<String, Set<String>> =
        tables.associate { table ->
            table.name to queryRows(SyncValidationSql.tableInfoQuery(table.name)).mapNotNull { it.getOrNull(1) }.toSet()
        }
}
