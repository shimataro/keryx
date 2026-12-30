package works.merc.keryx.app.data.cloud

import io.ktor.client.request.HttpRequestData
import io.ktor.http.content.OutgoingContent
import io.ktor.http.decodeURLQueryComponent

/**
 * The decoded name/value pairs of this request's URL-encoded form body, in the order they were sent
 * and with any repeated name kept, so a test can compare the whole form with one assertion.
 */
internal fun HttpRequestData.formPairs(): List<Pair<String, String>> =
    (body as OutgoingContent.ByteArrayContent).bytes().decodeToString().split('&').map { field ->
        fun decode(part: String) = part.decodeURLQueryComponent(plusIsSpace = true)
        decode(field.substringBefore('=')) to decode(field.substringAfter('=', ""))
    }
