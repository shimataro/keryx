package works.merc.keryx.app.platform

/**
 * SHA-256 of bytes the caller has read, provided per-platform because commonMain has no crypto.
 * (Hashing a whole file is [ContentDigest]'s job.)
 */
expect object Sha256 {
    /** SHA-256 of [input] (32 bytes). */
    fun digest(input: ByteArray): ByteArray

    /**
     * SHA-256 of the pieces [feed] hands to the function it gets, in that order, as one input; no piece is kept, so an
     * input too large for memory can be read piece by piece.
     */
    fun digestOf(feed: (update: (ByteArray) -> Unit) -> Unit): ByteArray
}
