package works.merc.keryx.app.domain

import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.data.local.db.Articles

/** Why the text of an opened article cannot be shown ([SyncRepository.fetchBody]), for each UI to say with what to do about it. */
enum class BodyProblem {
    /** No cloud storage is connected, so there is nowhere to fetch it from. */
    NOT_CONNECTED,

    /** The cloud storage no longer accepts the sign-in. */
    SIGN_IN_NEEDED,

    /** The cloud storage could not be reached, or did not answer. */
    UNREACHABLE,

    /** Not where this device knows it to be, or not usable: a sync finds out where it is now. */
    NOT_FOUND,

    /** This device could not save or read it: a full disk, or a database busy for longer than a write waits. */
    LOCAL_FAULT,

    /** In a file only a newer version of the app reads. */
    NEWER_VERSION,
}

/**
 * Whether this article has a text that is not on this device, so there is nothing to show: unlike an article whose feed
 * gave none ([ArticleBody.KIND_NONE]), or one holding an earlier text than the one it names, which is shown until the
 * next sync brings the other.
 */
val Articles.isBodyMissing: Boolean
    get() = body_hash != null && held_body_hash != body_hash && content.isNullOrBlank() && summary.isNullOrBlank()
