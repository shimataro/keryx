package works.merc.keryx.app.platform

/**
 * Performs the ATTACH-DATABASE merge on a single dedicated DB connection.
 *
 * This must NOT go through the app's SQLDelight driver: on desktop that driver
 * runs each statement on any of several connections, so an `ATTACH` might not
 * be visible to the subsequent merge statements, and would stay on its connection. Doing the whole merge on one
 * connection (and committing) keeps the attachment alive; the SQLDelight driver
 * then reads the committed result on its next query.
 */
expect object DatabaseMerger {
    /**
     * Attaches [cloudDbPath] to the local DB at [localDbPath], verifies the
     * cloud schema is not newer than [localSchemaVersion] (throws
     * [works.merc.keryx.app.core.SchemaVersionException] if it is), runs
     * [mergeStatements] in a transaction, then detaches.
     *
     * A merge failure caused by a corrupt cloud DB or by cloud data this app's schema cannot
     * represent (a UNIQUE/NOT NULL/FOREIGN KEY violation, a foreign/legacy table layout) is
     * classified and rethrown as [works.merc.keryx.app.core.CloudDataIncompatibleException]. Any
     * other SQL error is rethrown unchanged.
     */
    fun merge(
        localDbPath: String,
        cloudDbPath: String,
        localSchemaVersion: Long,
        mergeStatements: List<String>,
    )

    /**
     * [merge] for a transport file (a delta, a base, or the fold of several — see "Receiving" in
     * `docs/sync-architecture.md`) rather than a pre-delta database: `KeryxDatabase.Schema.migrate` is
     * never run on it (it would add the device-local tables and triggers). Before attaching, the file
     * is brought to [works.merc.keryx.app.domain.TransportSchema.VERSION]
     * ([TransportFiles.prepareForMerge] — a newer file is a
     * [works.merc.keryx.app.core.SchemaVersionException]); its `user_version` is checked against that
     * version, and the ambiguous `SQLITE_ERROR` case is resolved against the transport schema
     * ([TransportFiles.schemaMatches]) instead of the local one. Everything else — the dedicated
     * connection, the single transaction, the failure classification — is [merge]'s.
     */
    fun mergeTransport(
        localDbPath: String,
        transportPath: String,
        mergeStatements: List<String>,
    )

    /**
     * Validates that the database at [dbPath] carries the schema (tables and columns)
     * [works.merc.keryx.app.domain.MergeSql] needs for [schemaVersion].
     *
     * Must be updated when [works.merc.keryx.app.data.local.db.KeryxDatabase.Schema.version]
     * is bumped and [works.merc.keryx.app.domain.MergeSql] references new tables or columns.
     *
     * @return `true` if structurally compatible, `false` if definitely incompatible, `null` when
     * this build has no expectation registered for [schemaVersion] (undetermined — e.g. a schema
     * bump the expectation table forgot to cover). Callers must treat `null` the same as `true`:
     * an undetermined verdict must never be used to offer a destructive reset.
     */
    fun validateSchema(dbPath: String, schemaVersion: Long): Boolean?
}
