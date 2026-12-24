package works.merc.keryx.app.platform

import java.security.MessageDigest

actual object Sha256 {
    actual fun digest(input: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(input)

    actual fun digestOf(feed: (update: (ByteArray) -> Unit) -> Unit): ByteArray =
        MessageDigest.getInstance("SHA-256").also { digest -> feed(digest::update) }.digest()
}
