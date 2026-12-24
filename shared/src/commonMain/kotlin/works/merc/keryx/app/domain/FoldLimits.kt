package works.merc.keryx.app.domain

import works.merc.keryx.app.core.KS_COMPACT_DELTA_BYTES
import works.merc.keryx.app.core.KS_COMPACT_MAX_INPUT_BYTES

/**
 * When a fold is due and how much of it is done at once, in bytes of deltas as the cloud holds them.
 *
 * @property due the uncovered deltas a fold is due at, however few they are.
 * @property input what one fold takes in at most (and at least one delta).
 */
data class FoldLimits(
    val due: Long = KS_COMPACT_DELTA_BYTES,
    val input: Long = KS_COMPACT_MAX_INPUT_BYTES,
)
