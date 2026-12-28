package works.merc.keryx.app.ui.i18n

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import works.merc.keryx.app.domain.BodyProblem
import works.merc.keryx.app.resources.Res
import works.merc.keryx.app.resources.article_body_local_fault
import works.merc.keryx.app.resources.article_body_newer_version
import works.merc.keryx.app.resources.article_body_not_connected
import works.merc.keryx.app.resources.article_body_not_found
import works.merc.keryx.app.resources.article_body_sign_in_needed
import works.merc.keryx.app.resources.article_body_unreachable

/** What the reader says in place of an article's text for each [BodyProblem]: why it is not there, and what to do. */
@Composable
internal fun bodyProblemMessages(): Map<BodyProblem, String> =
    BodyProblem.entries.associateWith { stringResource(bodyProblemResource(it)) }

/** The string resource each [BodyProblem] is shown as. */
internal fun bodyProblemResource(problem: BodyProblem): StringResource = when (problem) {
    BodyProblem.NOT_CONNECTED -> Res.string.article_body_not_connected
    BodyProblem.SIGN_IN_NEEDED -> Res.string.article_body_sign_in_needed
    BodyProblem.UNREACHABLE -> Res.string.article_body_unreachable
    BodyProblem.NOT_FOUND -> Res.string.article_body_not_found
    BodyProblem.LOCAL_FAULT -> Res.string.article_body_local_fault
    BodyProblem.NEWER_VERSION -> Res.string.article_body_newer_version
}
