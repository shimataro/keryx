package works.merc.keryx.app.domain

import works.merc.keryx.app.core.SyncFileNames
import works.merc.keryx.app.core.TRANSPORT_HASH_HEX_DIGITS
import works.merc.keryx.app.core.TRANSPORT_HASH_HEX_DIGITS_EARLIER
import works.merc.keryx.app.domain.ColumnKind.BOOLEAN
import works.merc.keryx.app.domain.ColumnKind.COUNT
import works.merc.keryx.app.domain.ColumnKind.ID
import works.merc.keryx.app.domain.ColumnKind.INTEGER
import works.merc.keryx.app.domain.ColumnKind.STAMP
import works.merc.keryx.app.domain.ColumnKind.TEXT

/**
 * The schema of a transport file — a delta or a base (see "Transport schema" in
 * `docs/sync-architecture.md`).
 *
 * A transport file holds the six synced tables with their synced columns only (no `feeds` fetch
 * state, no `articles.search_text` or `held_body_hash`), with primary keys and NOT NULL but **no UNIQUE or foreign-key
 * constraints** — a base folds rows from several devices, and two devices can legitimately hold
 * different ids for the same tag name — plus the metadata tables: `ks_meta`, `ks_vector` and
 * `ks_covered`, and from version 4 `ks_seen` and `ks_checkpoint`. A tag's or folder's `v2_id` travels with it as well: the id it carried before the
 * v2→v3 migration re-keyed it, which gives every receiver the identity edge linking rows renamed
 * differently on two devices before they upgraded (`V2IdentitySql`). Version 2 also adds the identity edge tables
 * `folder_v2_edges` / `tag_v2_edges` ([V2_EDGE_TABLES]): the sender's `ks_v2_edge`, carried by full
 * sends and bases (and, for an edge a pre-delta merge added while capture was on, by an ordinary
 * delta) and folded by union. Version 3 adds `feed_edges` ([FEED_EDGES]): the sender's `ks_feed_edge`,
 * the feed ids that ever shared a URL. Version 4 chains the vector ([KS_VECTOR]'s `chain`, see [TransportChain]):
 * a base's vector vouches for the copies it folded by name, not for every file of a `(device, seq)`, which adds
 * `ks_covered.fork`, `ks_seen` and `ks_checkpoint`; it also names every article's body (`body_kind`, `body_hash`). Version 5 adds
 * what a cache cleanup judged a deletion by (`articles.deleted_cached_at`). `KeryxDatabase.Schema.migrate` is never run on a
 * transport file.
 *
 * Pure data; the DDL is generated from the same [TableSpec]s the validation reads, so the two
 * cannot drift.
 */
object TransportSchema {

    /** The transport format this build writes (`PRAGMA user_version` of a transport file). */
    const val VERSION: Long = 5L

    /**
     * The first version whose bases carry a chained vector ([KS_VECTOR]): a base of an earlier one, known by its
     * `ks_meta.format`, says nothing of which copies it folded.
     */
    const val FIRST_CHAINED_VERSION: Long = 4L

    private val FOLDERS_V1 = TableSpec(
        "folders",
        listOf(
            req("id", ID), req("name", TEXT), req("sort_order", INTEGER), opt("deleted_at", STAMP),
            req("updated_at", STAMP), req("created_at", STAMP), opt("name_updated_at", STAMP),
            opt("sort_order_updated_at", STAMP),
        ),
        primaryKey = listOf("id"),
    )

    private val FOLDERS_V2 = TableSpec(
        "folders",
        listOf(
            req("id", ID), req("name", TEXT), req("sort_order", INTEGER), opt("deleted_at", STAMP),
            req("updated_at", STAMP), req("created_at", STAMP), opt("name_updated_at", STAMP),
            opt("sort_order_updated_at", STAMP), opt("v2_id", TEXT),
        ),
        primaryKey = listOf("id"),
    )

    private val FEEDS_V1 = TableSpec(
        "feeds",
        listOf(
            req("id", ID), req("url", TEXT), opt("site_url", TEXT), req("title", TEXT), opt("description", TEXT),
            opt("favicon_url", TEXT), opt("custom_title", TEXT), opt("folder_id", ID), opt("deleted_at", STAMP),
            req("updated_at", STAMP), req("created_at", STAMP), req("sort_order", INTEGER),
            opt("folder_updated_at", STAMP), opt("sort_order_updated_at", STAMP),
            opt("custom_title_updated_at", STAMP), opt("deleted_updated_at", STAMP),
        ),
        primaryKey = listOf("id"),
    )

    private val TAGS_V1 = TableSpec(
        "tags",
        listOf(
            req("id", ID), req("name", TEXT), opt("color", TEXT), req("sort_order", INTEGER), opt("deleted_at", STAMP),
            req("updated_at", STAMP), req("created_at", STAMP), opt("name_updated_at", STAMP),
            opt("color_updated_at", STAMP), opt("sort_order_updated_at", STAMP),
        ),
        primaryKey = listOf("id"),
    )

    private val TAGS_V2 = TableSpec(
        "tags",
        listOf(
            req("id", ID), req("name", TEXT), opt("color", TEXT), req("sort_order", INTEGER), opt("deleted_at", STAMP),
            req("updated_at", STAMP), req("created_at", STAMP), opt("name_updated_at", STAMP),
            opt("color_updated_at", STAMP), opt("sort_order_updated_at", STAMP), opt("v2_id", TEXT),
        ),
        primaryKey = listOf("id"),
    )

    private val ARTICLES_V1 = TableSpec(
        "articles",
        listOf(
            req("id", ID), req("feed_id", ID), req("guid", TEXT), req("url", TEXT), req("title", TEXT),
            opt("summary", TEXT), opt("content", TEXT), opt("author", TEXT), opt("published_at", INTEGER),
            opt("thumbnail_url", TEXT), req("is_read", BOOLEAN), opt("read_at", STAMP), req("is_starred", BOOLEAN),
            opt("starred_at", STAMP), req("cached_at", STAMP), req("updated_at", STAMP), req("created_at", STAMP),
            opt("deleted_at", STAMP), opt("deleted_updated_at", STAMP), opt("body_updated_at", STAMP),
        ),
        primaryKey = listOf("id"),
    )

    /**
     * `articles` of version 4: [ARTICLES_V1] plus the body's name (`body_kind`, `body_hash`, see
     * [works.merc.keryx.app.core.ArticleBody]). `content` / `summary` are the text of that body, or both NULL when the file
     * leaves it out.
     */
    private val ARTICLES_V4 = ARTICLES_V1.plus(req("body_kind", COUNT, default = "0")).plus(opt("body_hash", ID))

    /**
     * `articles` of version 5: [ARTICLES_V4] plus `deleted_cached_at`, the `cached_at` a cache cleanup judged a deleted
     * article by ([works.merc.keryx.app.data.local.articleVisibleSql]).
     */
    private val ARTICLES_V5 = ARTICLES_V4.plus(opt("deleted_cached_at", STAMP))

    private val FEED_TAGS_V1 = TableSpec(
        "feed_tags",
        listOf(req("feed_id", ID), req("tag_id", ID), opt("deleted_at", STAMP), req("updated_at", STAMP)),
        primaryKey = listOf("feed_id", "tag_id"),
    )

    private val GLOBAL_SETTINGS_V1 = TableSpec(
        "global_settings",
        listOf(req("key", ID), req("value", TEXT), req("updated_at", STAMP)),
        primaryKey = listOf("key"),
    )

    /**
     * `folder_v2_edges(v2_id, id)` (version 2): identity edges of folders — a pre-upgrade id and a row
     * id it was re-keyed to — the sender's `ks_v2_edge` rows of kind `folder`. Filled in full by full sends
     * and bases, in a delta only with the edges recorded in the outbox (`ks_capture_v2_edge_insert`),
     * folded by union ([ReduceSql]), and merged into the receiver's `ks_v2_edge`. No reference check: an edge means something without its rows.
     * `v2_id` has the kind of the rows' own `v2_id` (any text), since a fold derives edges from them.
     */
    private val FOLDER_V2_EDGES = TableSpec(
        "folder_v2_edges",
        listOf(req("v2_id", TEXT), req("id", ID)),
        primaryKey = listOf("v2_id", "id"),
    )

    /** `tag_v2_edges(v2_id, id)` (version 2): [FOLDER_V2_EDGES] for tags (`ks_v2_edge` kind `tag`). */
    private val TAG_V2_EDGES = TableSpec(
        "tag_v2_edges",
        listOf(req("v2_id", TEXT), req("id", ID)),
        primaryKey = listOf("v2_id", "id"),
    )

    /**
     * `feed_edges(a, b)` (version 3): feed identity edges — two feed ids that shared a `url` at some
     * point, normalized `a < b` — the sender's `ks_feed_edge`. Filled in full by full sends and bases
     * ([DeltaExportSql.edgeStatements]), in a delta with the edges recorded in the outbox
     * (`ks_capture_feed_edge_insert`), folded by union plus the URL collisions a fold sees ([ReduceSql]),
     * and merged into the receiver's `ks_feed_edge`. No reference check: an edge means something
     * without its rows.
     */
    private val FEED_EDGES = TableSpec(
        "feed_edges",
        listOf(req("a", ID), req("b", ID)),
        primaryKey = listOf("a", "b"),
    )

    /**
     * `ks_part(name, size, rows)` (version 4): the segments of a base — files holding article rows that are part of this
     * base as if it carried them itself. [name] is a segment's file name, `size` its size in the cloud, `rows` its number of
     * articles. A base is received only once every one of them is. Empty in any other file.
     */
    val KS_PART = TableSpec(
        "ks_part",
        listOf(req("name", ID), req("size", COUNT), req("rows", COUNT)),
        primaryKey = listOf("name"),
    )

    /**
     * `body_locations(hash, seq, count, pack)` (version 4): where the text of a body the file's articles name
     * (`articles.body_hash`) is kept: piece `seq` of `count` in the body file `pack` ([BodyFileName]). A body can have
     * several, in different body files.
     */
    val BODY_LOCATIONS = TableSpec(
        "body_locations",
        listOf(req("hash", ID), req("seq", COUNT), req("count", COUNT), req("pack", ID)),
        primaryKey = listOf("hash", "seq", "count", "pack"),
    )

    /**
     * `ks_body_file(name, size)` (version 4, bases only): the body files the articles of the base's segments have their
     * texts in, each with its size in the cloud, 0 while that is not known. Not needed to receive the base; but nothing is
     * deleted on its account until every one of them is there, since a delta it covers may hold the texts too.
     */
    val KS_BODY_FILE = TableSpec("ks_body_file", listOf(req("name", ID), req("size", COUNT)), primaryKey = listOf("name"))

    /** `ks_meta(key, value)`: the file's identity; keys are [MetaKeys]. */
    private val KS_META = TableSpec("ks_meta", listOf(req("key", ID), req("value", TEXT)), primaryKey = listOf("key"))

    /**
     * `ks_vector(device, seq)` (versions 1–3, filled in bases only): per device, the highest `seq` such that every
     * delta `1..seq` of that device is covered.
     */
    private val KS_VECTOR_V1 = TableSpec("ks_vector", listOf(req("device", ID), req("seq", COUNT)), primaryKey = listOf("device"))

    /**
     * `ks_vector(device, seq, chain)` (version 4, filled in bases only): per device, the head of the chain of copies
     * the base folded — one copy per `seq` from 1 to `seq`, each identified by its file name — and `chain`, the hash
     * that names that exact sequence ([TransportChain]). Empty in a file migrated from version 3 (no chain known: it
     * never matches another, so such a base is never taken to share a lineage).
     */
    private val KS_VECTOR = KS_VECTOR_V1.plus(req("chain", TEXT, default = "''"))

    /**
     * `ks_covered(name, created_at)` (versions 1–3, filled in bases only): the delta file names this base folded
     * that its vector does not imply, each with the delta's creation time (its `ks_meta.created_at`;
     * NULL when unknown) — what garbage collection and vector extension measure a delta's age by.
     */
    private val KS_COVERED_V1 = TableSpec("ks_covered", listOf(req("name", ID), opt("created_at", STAMP)), primaryKey = listOf("name"))

    /**
     * `ks_covered(name, created_at, fork)` (version 4): [KS_COVERED_V1] plus `fork` — 1 for a copy this base folded at a
     * `seq` its vector reaches that is not on its chain (a cloned database's duplicate, or the other side of two
     * lineages a fold met); such a name is never dropped, so a copy the chain does not name is never taken as implied.
     */
    private val KS_COVERED = KS_COVERED_V1.plus(req("fork", BOOLEAN, default = "0"))

    /**
     * `ks_seen(device, seq, name, chain)` (version 4, bases only): the copies on the vector's chains a fold's listing
     * showed, each with the chain's value right after it — what lets a listed delta be implied by name, and what tells
     * a fold that another base's head lies on this base's chain. Rows of names no longer listed are dropped by the next
     * fold, so it stays as large as the listing at most.
     */
    private val KS_SEEN = TableSpec(
        "ks_seen",
        listOf(req("device", ID), req("seq", COUNT), req("name", ID), req("chain", TEXT)),
        primaryKey = listOf("name", "chain"),
    )

    /**
     * `ks_checkpoint(device, seq, chain)` (version 4, bases only): heads of other bases this base folded (and the
     * losing head of two lineages a fold met), kept while a base with that head is listed — what lets this base
     * replace them.
     */
    private val KS_CHECKPOINT = TableSpec(
        "ks_checkpoint",
        listOf(req("device", ID), req("seq", COUNT), req("chain", TEXT)),
        primaryKey = listOf("device", "seq", "chain"),
    )

    /**
     * The six synced tables of the current transport version, in FK-safe order. They are exactly
     * the local schema's synced columns minus `articles.search_text` and `articles.held_body_hash` (pinned by a test).
     */
    val SYNCED_TABLES: List<TableSpec> =
        listOf(FOLDERS_V2, FEEDS_V1, TAGS_V2, ARTICLES_V5, FEED_TAGS_V1, GLOBAL_SETTINGS_V1)

    /** The synced tables of version 4, whose articles do not say what a deletion was judged by. */
    val SYNCED_TABLES_V4: List<TableSpec> =
        listOf(FOLDERS_V2, FEEDS_V1, TAGS_V2, ARTICLES_V4, FEED_TAGS_V1, GLOBAL_SETTINGS_V1)

    /** The synced tables of versions 2 and 3, whose articles do not name their body. */
    val SYNCED_TABLES_V2: List<TableSpec> =
        listOf(FOLDERS_V2, FEEDS_V1, TAGS_V2, ARTICLES_V1, FEED_TAGS_V1, GLOBAL_SETTINGS_V1)

    /**
     * The version-1 shape of the synced tables, kept for migration expectations. Version 2 only
     * added the optional `v2_id` column to folders and tags.
     */
    val SYNCED_TABLES_V1: List<TableSpec> =
        listOf(FOLDERS_V1, FEEDS_V1, TAGS_V1, ARTICLES_V1, FEED_TAGS_V1, GLOBAL_SETTINGS_V1)

    /** The metadata tables of versions 1–3. */
    val META_TABLES_V1: List<TableSpec> = listOf(KS_META, KS_VECTOR_V1, KS_COVERED_V1)

    /** The metadata tables of the current version, present (possibly empty) in every transport file. */
    val META_TABLES: List<TableSpec> = listOf(KS_META, KS_VECTOR, KS_COVERED, KS_SEEN, KS_CHECKPOINT)

    /** What a file of the current version keeps in other files: a base's segments, and its articles' bodies. */
    val PART_TABLES: List<TableSpec> = listOf(KS_PART, BODY_LOCATIONS, KS_BODY_FILE)

    /**
     * The tag / folder identity edge tables (`folder_v2_edges`, `tag_v2_edges`), present (possibly
     * empty) in every file of version 2 on: the sender's `ks_v2_edge`, split by kind.
     */
    val V2_EDGE_TABLES: List<TableSpec> = listOf(FOLDER_V2_EDGES, TAG_V2_EDGES)

    /**
     * The identity edge tables of the current transport version ([V2_EDGE_TABLES], then `feed_edges`,
     * present (possibly empty) in every file of version 3 on): not synced tables — they are not local columns — but the sender's
     * `ks_v2_edge` (split by kind) and `ks_feed_edge`.
     */
    val EDGE_TABLES: List<TableSpec> = V2_EDGE_TABLES + FEED_EDGES

    /**
     * Every table a transport file of a given version must have, by `user_version`. A version
     * missing here is undetermined, never "corrupt" (an unregistered version must not lead to a
     * destructive reset).
     */
    val EXPECTED_TABLES: Map<Long, List<TableSpec>> = mapOf(
        1L to SYNCED_TABLES_V1 + META_TABLES_V1,
        2L to SYNCED_TABLES_V2 + V2_EDGE_TABLES + META_TABLES_V1,
        3L to SYNCED_TABLES_V2 + EDGE_TABLES + META_TABLES_V1,
        4L to SYNCED_TABLES_V4 + EDGE_TABLES + META_TABLES + PART_TABLES,
        5L to SYNCED_TABLES + EDGE_TABLES + META_TABLES + PART_TABLES,
    )

    /** The `CREATE TABLE` statements of a fresh transport file of [VERSION]. */
    val ddl: List<String> = EXPECTED_TABLES.getValue(VERSION).map(::createTable)

    /** One transport migration step: [statements] bring a file from [from] to [to]. */
    data class Migration(val from: Long, val to: Long, val statements: List<String>) {
        init {
            require(to > from) { "A migration must move forward" }
        }
    }

    /**
     * Transport migrations, in order. The 1→2 step adds the optional `v2_id` column to folders and
     * tags and creates the (empty) tag / folder identity edge tables; the 2→3 step creates the (empty)
     * feed identity edge table; the 3→4 step adds an empty `ks_vector.chain` and a zero `ks_covered.fork` and creates
     * the (empty) `ks_seen` and `ks_checkpoint` — a version-3 base so migrated knows no chain, and is received from but
     * never folded into a current base ([works.merc.keryx.app.platform.TransportFiles.fold]) — and the columns that name an
     * article's body, which SQL cannot fill: every run of these migrations is followed by
     * [works.merc.keryx.app.platform.TransportBodyNames]; the 4→5 step adds `deleted_cached_at`, NULL: what an earlier build's
     * deletion was judged by is not known. Older transport files
     * without them can still be validated and merged.
     */
    val MIGRATIONS: List<Migration> = listOf(
        Migration(
            1, 2,
            listOf(
                "ALTER TABLE folders ADD COLUMN v2_id TEXT",
                "ALTER TABLE tags ADD COLUMN v2_id TEXT",
            ) + V2_EDGE_TABLES.map(::createTable),
        ),
        Migration(2, 3, listOf(createTable(FEED_EDGES))),
        Migration(
            3, 4,
            listOf(
                "ALTER TABLE ks_vector ADD COLUMN ${columnDefinition(KS_VECTOR.columns.single { it.name == "chain" })}",
                "ALTER TABLE ks_covered ADD COLUMN ${columnDefinition(KS_COVERED.columns.single { it.name == "fork" })}",
                createTable(KS_SEEN),
                createTable(KS_CHECKPOINT),
                createTable(KS_PART),
                createTable(BODY_LOCATIONS),
                createTable(KS_BODY_FILE),
            ) + listOf("body_kind", "body_hash").map { name ->
                "ALTER TABLE articles ADD COLUMN ${columnDefinition(ARTICLES_V4.columns.single { it.name == name })}"
            },
        ),
        Migration(
            4, 5,
            listOf("ALTER TABLE articles ADD COLUMN ${columnDefinition(ARTICLES_V5.columns.single { it.name == "deleted_cached_at" })}"),
        ),
    )

    /**
     * The chain of [MIGRATIONS] that brings a file from [from] up to [to] (empty when they are
     * equal), or `null` when no contiguous chain exists — undetermined, never "corrupt".
     */
    fun migrationPath(from: Long, to: Long = VERSION, migrations: List<Migration> = MIGRATIONS): List<Migration>? {
        if (from > to) return null
        val path = mutableListOf<Migration>()
        var current = from
        while (current < to) {
            val step = migrations.firstOrNull { it.from == current && it.to <= to } ?: return null
            path += step
            current = step.to
        }
        return path
    }

    /** `ks_meta` keys. */
    object MetaKeys {
        /** The transport format version the file was written in. */
        const val FORMAT = "format"

        /** The generation id (the `<gen>` of the file name). */
        const val GENERATION = "generation"

        /** The writing device's sync identity (the `<dev>` of the file name). */
        const val DEVICE = "device"

        /** When the file was created (Unix millis). */
        const val CREATED_AT = "created_at"

        /** `delta`, `base` or `segment` ([TransportFileKind.metaValue]). */
        const val KIND = "kind"

        /** The delta's `seq` or the base's `n` (the number of the file name). */
        const val NUMBER = "number"

        /** Every key a valid file carries. */
        val ALL: List<String> = listOf(FORMAT, GENERATION, DEVICE, CREATED_AT, KIND, NUMBER)
    }

    private fun columnDefinition(column: ColumnSpec): String =
        "\"${column.name}\" ${column.kind.declaredType}" + (if (column.notNull) " NOT NULL" else "") +
            (column.default?.let { " DEFAULT $it" } ?: "")

    internal fun createTable(table: TableSpec): String {
        val columns = table.columns.joinToString(",\n    ", transform = ::columnDefinition)
        val primaryKey = table.primaryKey.joinToString(", ") { "\"$it\"" }
        return "CREATE TABLE \"${table.name}\" (\n    $columns,\n    PRIMARY KEY ($primaryKey)\n)"
    }
}

/** Whether a transport file is a delta, a base, or a segment: a part of a base ([TransportSchema.KS_PART]). */
enum class TransportFileKind(
    /** The kind's letter in the file name (`ks-<gen>-<token>-…`). */
    val token: String,
    /** The kind's `ks_meta.kind` value. */
    val metaValue: String,
) {
    DELTA("d", "delta"),
    BASE("b", "base"),
    SEGMENT("s", "segment"),
    ;

    companion object {
        fun fromToken(token: String): TransportFileKind? = entries.firstOrNull { it.token == token }
    }
}

/**
 * The cloud path of the file a listing names [name] (a basename, as [CloudFileEntry.name] carries it).
 * Every sync file lives at the folder's root, so this is the one place a listed name becomes a path.
 */
internal fun cloudPathOf(name: String): String = "/$name"

/**
 * A transport file's name, `ks-<gen>-d-<dev>-<seq>-<createdAt>-<hash>.db.gz` (delta) or
 * `ks-<gen>-b-<dev>-<n>-<createdAt>-<hash>.db.gz` (base).
 *
 * `<gen>` and `<dev>` are lowercase UUIDs (8-4-4-4-12 hex digits), the number is a positive decimal
 * without leading zeros (at most 18 digits, so it always fits a Long), `<createdAt>` is the file's
 * `ks_meta.created_at` (Unix millis, a non-negative decimal without leading zeros, at most 18
 * digits) — so a file's age is known from its name alone ([BaseCoverage.covers]) — and `<hash>` is the
 * first [TRANSPORT_HASH_HEX_DIGITS] (32) lowercase hex digits of the SHA-256 of the uncompressed file, or
 * [TRANSPORT_HASH_HEX_DIGITS_EARLIER] (12) in an earlier build's generation — what this build writes is always 32, so
 * two different files of one device, number and millisecond cannot share a name. Construction enforces the same rules [parse] does, so a built name always
 * parses back, and only names that passed them are ever embedded in SQL.
 */
data class TransportFileName(
    val generation: String,
    val kind: TransportFileKind,
    val device: String,
    val number: Long,
    /** The file's creation time (its `ks_meta.created_at`), Unix millis. */
    val createdAt: Long,
    val hash: String,
) {
    init {
        require(isSyncId(generation)) { "Not a generation id" }
        require(isSyncId(device)) { "Not a device id" }
        require(number in 1..MAX_NUMBER) { "File number out of range" }
        require(createdAt in 0..MAX_NUMBER) { "Creation time out of range" }
        require(HASH.matches(hash)) { "Not a 32- or 12-digit lowercase hex hash" }
    }

    /** The file name. */
    val fileName: String get() = "ks-$generation-${kind.token}-$device-$number-$createdAt-$hash.db.gz"

    override fun toString(): String = fileName

    companion object {
        private val HASH = Regex("^(?:[0-9a-f]{$TRANSPORT_HASH_HEX_DIGITS}|[0-9a-f]{$TRANSPORT_HASH_HEX_DIGITS_EARLIER})$")

        /** The largest number or creation time a name may carry (18 decimal digits). */
        private const val MAX_NUMBER = 999_999_999_999_999_999L

        /** Whether [value] is a well-formed generation or device id (a lowercase UUID). */
        fun isSyncId(value: String): Boolean = SyncFileNames.isSyncId(value)

        /** The listing prefix of every transport file of [generation]. */
        fun prefixOf(generation: String): String {
            require(isSyncId(generation)) { "Not a generation id" }
            return "ks-$generation-"
        }

        /** Parses [name], or returns `null` for anything that is not exactly a delta's or a base's name. */
        fun parse(name: String): TransportFileName? = parse(name, SyncFileNames.TRANSPORT)

        /** Parses [name], or returns `null` for anything that is not exactly a segment's name. */
        fun parseSegment(name: String): TransportFileName? = parse(name, SyncFileNames.SEGMENT)

        /** Parses [name] as that of any file of a generation: a delta, a base or a segment. */
        fun parseAny(name: String): TransportFileName? = parse(name) ?: parseSegment(name)

        private fun parse(name: String, pattern: Regex): TransportFileName? {
            val match = pattern.matchEntire(name) ?: return null
            val (generation, token, device, number, createdAt, hash) = match.destructured
            return TransportFileName(
                generation = generation,
                kind = TransportFileKind.fromToken(token) ?: return null,
                device = device,
                number = number.toLongOrNull() ?: return null,
                createdAt = createdAt.toLongOrNull() ?: return null,
                hash = hash,
            )
        }
    }
}

/** The identity written into a new transport file's `ks_meta` ([works.merc.keryx.app.platform.TransportFiles.createEmpty]). */
data class TransportMeta(
    val generation: String,
    val kind: TransportFileKind,
    val device: String,
    val number: Long,
    val createdAt: Long,
) {
    init {
        require(TransportFileName.isSyncId(generation)) { "Not a generation id" }
        require(TransportFileName.isSyncId(device)) { "Not a device id" }
        require(number >= 1) { "File number out of range" }
        require(createdAt >= 0) { "Negative creation time" }
    }

    /**
     * The name of the file carrying this meta whose uncompressed content's SHA-256 is [sha256] (hex): its first
     * [TRANSPORT_HASH_HEX_DIGITS] digits, lowercased.
     */
    fun fileName(sha256: String): TransportFileName =
        TransportFileName(generation, kind, device, number, createdAt, sha256.lowercase().take(TRANSPORT_HASH_HEX_DIGITS))

    /** The name without its hash, `ks-<gen>-<d|b|s>-<dev>-<number>-<createdAt>` — what a base's own chain entry carries. */
    val namePrefix: String get() = "ks-$generation-${kind.token}-$device-$number-$createdAt"

    /** The `ks_meta` rows, key to value. */
    val rows: Map<String, String>
        get() = mapOf(
            TransportSchema.MetaKeys.FORMAT to TransportSchema.VERSION.toString(),
            TransportSchema.MetaKeys.GENERATION to generation,
            TransportSchema.MetaKeys.DEVICE to device,
            TransportSchema.MetaKeys.CREATED_AT to createdAt.toString(),
            TransportSchema.MetaKeys.KIND to kind.metaValue,
            TransportSchema.MetaKeys.NUMBER to number.toString(),
        )
}

/** `ks_vector` arithmetic for folding bases (see "Bases and Garbage Collection"). */
object TransportVector {
    /** Component-wise maximum of two vectors. */
    fun combine(a: Map<String, Long>, b: Map<String, Long>): Map<String, Long> =
        (a.keys + b.keys).associateWith { maxOf(a[it] ?: 0L, b[it] ?: 0L) }

    /**
     * Extends [vector] over the deltas in [covered] that continue it without a gap: for each device,
     * while the delta `vector[device] + 1` is covered, the component moves up by one. Covered deltas
     * past a gap leave the component where it is (they still count as covered names).
     */
    fun extend(vector: Map<String, Long>, covered: Collection<TransportFileName>): Map<String, Long> {
        val seqsByDevice = covered.filter { it.kind == TransportFileKind.DELTA }
            .groupBy({ it.device }, { it.number })
            .mapValues { (_, seqs) -> seqs.toSet() }
        val result = vector.toMutableMap()
        for ((device, seqs) in seqsByDevice) {
            var seq = result[device] ?: 0L
            while ((seq + 1) in seqs) seq++
            if (seq > 0) result[device] = seq
        }
        return result
    }
}
