package works.merc.keryx.app.domain

import works.merc.keryx.app.core.SyncFileNames

/**
 * The name of a body file, `ks-p-<createdAt>-<pieces>-<hash>.db.gz`: a file of article bodies ([BodyFileSchema]), written
 * once and never rewritten. [pieces] is how many pieces it holds, so how much of it is still in use shows without it. It names no generation, since the bodies stay where they are when the generation changes. [hash] is the
 * start of the SHA-256 of the uncompressed file, as in a [TransportFileName].
 */
data class BodyFileName(val createdAt: Long, val pieces: Int, val hash: String) {
    init {
        require(SyncFileNames.BODY_FILE.matches(fileName)) { "Not a body file's name" }
    }

    /** The file name. */
    val fileName: String get() = "ks-p-$createdAt-$pieces-$hash.db.gz"

    /** The name of the marker that says the file is unusable ([SyncFileNames.UNUSABLE_BODY_FILE_MARKER]). */
    val unusableMarker: String get() = "ks-p-$createdAt-$pieces-$hash-unusable.json"

    override fun toString(): String = fileName

    companion object {
        /** Parses [name], or returns `null` for anything that is not exactly a body file's name. */
        fun parse(name: String): BodyFileName? {
            val (createdAt, pieces, hash) = SyncFileNames.BODY_FILE.matchEntire(name)?.destructured ?: return null
            return BodyFileName(createdAt.toLong(), pieces.toInt(), hash)
        }

        /** The body file the marker [name] says is unusable, or `null` for any other name. */
        fun parseUnusableMarker(name: String): BodyFileName? {
            val (createdAt, pieces, hash) = SyncFileNames.UNUSABLE_BODY_FILE_MARKER.matchEntire(name)?.destructured ?: return null
            return BodyFileName(createdAt.toLong(), pieces.toInt(), hash)
        }
    }
}
