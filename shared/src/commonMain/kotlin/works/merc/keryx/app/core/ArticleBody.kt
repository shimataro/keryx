package works.merc.keryx.app.core

import works.merc.keryx.app.platform.Sha256

/**
 * How an article's body — the text the reader shows, `content` or else `summary` — is named: by its kind and
 * the hash of its bytes (`articles.body_kind` / `body_hash`). Two bodies with one hash are one body, on every
 * device and in every sync file, so the definition here must never change.
 */
object ArticleBody {
    /** The article has no body. */
    const val KIND_NONE = 0L

    /** The body is the feed's `summary`. */
    const val KIND_SUMMARY = 1L

    /** The body is the feed's `content`; a `summary` beside it is not part of the body. */
    const val KIND_CONTENT = 2L

    /** Digits of the SHA-256 kept: 128 bits, far beyond any chance of two bodies sharing one. */
    private const val HASH_HEX_DIGITS = 32

    private const val REPLACEMENT = '\uFFFD'

    fun kindOf(content: Any?, summary: Any?): Long = when {
        content != null -> KIND_CONTENT
        summary != null -> KIND_SUMMARY
        else -> KIND_NONE
    }

    /**
     * The hash of the body [content] and [summary] make, or `null` for none: SHA-256 over the kind's digit and the
     * body's UTF-8 bytes. The text must be [wellFormed], or the bytes hashed can differ from those SQLite stores.
     */
    fun hashOf(content: String?, summary: String?): String? =
        hashOfBytes(content?.encodeToByteArray(), summary?.encodeToByteArray())

    /** [hashOf] over the stored bytes. */
    fun hashOfBytes(content: ByteArray?, summary: ByteArray?): String? {
        val body = content ?: summary ?: return null
        return hashOf(kindOf(content, summary), body)
    }

    /** The hash of the body of [kind] whose bytes are [body]. */
    fun hashOf(kind: Long, body: ByteArray): String = hashOfPieces(kind) { update -> update(body) }

    /** [hashOf] the body whose bytes [feed] hands over piece by piece, in order, so that it is never in memory whole. */
    fun hashOfPieces(kind: Long, feed: (update: (ByteArray) -> Unit) -> Unit): String = Sha256.digestOf { update ->
        update(kind.toString().encodeToByteArray())
        feed(update)
    }.toHexString().take(HASH_HEX_DIGITS)

    /**
     * [text] with every unpaired surrogate and every NUL replaced by U+FFFD ([text] itself when it has none). An unpaired
     * surrogate has no UTF-8 form, and each platform's SQLite binding and Kotlin's own encoder replace it differently; the
     * Apple driver's binding ends a text at its first NUL. So a body is made well-formed before it is hashed and stored.
     */
    fun wellFormed(text: String): String {
        val first = text.indices.firstOrNull { isReplaced(text, it) } ?: return text
        return buildString(text.length) {
            append(text, 0, first)
            for (i in first until text.length) append(if (isReplaced(text, i)) REPLACEMENT else text[i])
        }
    }

    private fun isReplaced(text: String, index: Int): Boolean {
        val c = text[index]
        return when {
            c == '\u0000' -> true
            c.isHighSurrogate() -> text.getOrNull(index + 1)?.isLowSurrogate() != true
            c.isLowSurrogate() -> text.getOrNull(index - 1)?.isHighSurrogate() != true
            else -> false
        }
    }
}
