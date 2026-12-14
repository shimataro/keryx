package works.merc.keryx.app.core

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/** The 16-byte magic string every valid SQLite database file starts with. */
private val SQLITE_FILE_HEADER = byteArrayOf(
    0x53, 0x51, 0x4c, 0x69, 0x74, 0x65, 0x20, 0x66,
    0x6f, 0x72, 0x6d, 0x61, 0x74, 0x20, 0x33, 0x00,
)

/**
 * Cheap O(1) check that [bytes] begins with SQLite's file magic. Not an integrity check — it only
 * rejects payloads that are definitely not a SQLite database (truncated, empty, an HTML error
 * page, an encrypted/foreign blob) before they are written to disk and opened.
 */
fun looksLikeSqliteFile(bytes: ByteArray?): Boolean =
    bytes != null &&
        bytes.size >= SQLITE_FILE_HEADER.size &&
        bytes.copyOf(SQLITE_FILE_HEADER.size).contentEquals(SQLITE_FILE_HEADER)

/**
 * The same check against a file on disk, reading only its first bytes.
 *
 * The sync DB is streamed to disk rather than held in memory, so this is the form the sync flow
 * actually uses: it inspects the 16-byte header without loading a payload whose whole point was
 * never to be loaded. A too-short file is rejected, like an unusable byte array.
 *
 * A file that cannot be read — missing, or an I/O error — **throws**: that is a local failure, not
 * the file's content failing the check, and a caller judging a downloaded cloud file must not take
 * it for a corrupt one. [looksLikeSqliteFile] is the form that folds it into `false`.
 */
fun hasSqliteHeader(path: String): Boolean {
    val header = ByteArray(SQLITE_FILE_HEADER.size)
    val read = SystemFileSystem.source(Path(path)).buffered().use { source ->
        source.readAtMostTo(header, 0, header.size)
    }
    return read == header.size && header.contentEquals(SQLITE_FILE_HEADER)
}

/**
 * [hasSqliteHeader], with a missing or unreadable file rejected rather than thrown — for a caller to
 * which such a file is simply not something it can use either way.
 */
fun looksLikeSqliteFile(path: String): Boolean =
    try {
        hasSqliteHeader(path)
    } catch (_: Exception) {
        false // absent or unreadable — not something we can merge either way
    }
