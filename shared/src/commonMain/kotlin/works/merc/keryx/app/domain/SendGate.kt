package works.merc.keryx.app.domain

import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Result

/**
 * Asked before each file of a send that is made of many — a first base, what a join queued —, since the network can turn
 * into one that forbids bulk transfers in the middle of it. What went up before the stop stays, and is not sent again: the
 * sent deltas are committed, and the next first base takes the body files over.
 *
 * @property stage how far the sync got, should the send stop.
 */
internal class SendGate(private val stage: DeferralStage, private val mayGoOn: suspend () -> Boolean) {
    /** Fails with [BulkSendStopped] once [mayGoOn] says no. */
    suspend fun pass(): Result<Unit> = if (mayGoOn()) Result.Ok(Unit) else Result.Err(BulkSendStopped(stage))
}

/**
 * A send stopped between two files by its [SendGate]. A marker that never leaves [DeltaSync]: its `sync` ends with
 * [SyncOutcome.DeferredForBulkTransfer] of [stage] instead, and a fold just ends. A failure until then, so that every step the send is part of
 * ends as when it fails.
 */
internal class BulkSendStopped(val stage: DeferralStage) : CloudStorageException("Stopped before a bulk transfer the network does not allow now")
