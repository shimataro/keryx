package works.merc.keryx.app.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CC_SHA256
import platform.CoreCrypto.CC_SHA256_CTX
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH
import platform.CoreCrypto.CC_SHA256_Final
import platform.CoreCrypto.CC_SHA256_Init
import platform.CoreCrypto.CC_SHA256_Update

actual object Sha256 {
    @OptIn(ExperimentalForeignApi::class)
    actual fun digest(input: ByteArray): ByteArray {
        val out = UByteArray(CC_SHA256_DIGEST_LENGTH)
        out.usePinned { o ->
            if (input.isEmpty()) {
                CC_SHA256(null, 0u, o.addressOf(0))
            } else {
                input.usePinned { i -> CC_SHA256(i.addressOf(0), input.size.convert(), o.addressOf(0)) }
            }
        }
        return out.asByteArray()
    }

    @OptIn(ExperimentalForeignApi::class)
    actual fun digestOf(feed: (update: (ByteArray) -> Unit) -> Unit): ByteArray = memScoped {
        val context = alloc<CC_SHA256_CTX>()
        CC_SHA256_Init(context.ptr)
        feed { piece ->
            if (piece.isNotEmpty()) piece.usePinned { CC_SHA256_Update(context.ptr, it.addressOf(0), piece.size.convert()) }
        }
        val out = UByteArray(CC_SHA256_DIGEST_LENGTH)
        out.usePinned { CC_SHA256_Final(it.addressOf(0), context.ptr) }
        out.asByteArray()
    }
}
