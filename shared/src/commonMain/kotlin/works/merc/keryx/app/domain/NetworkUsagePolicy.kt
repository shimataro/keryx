package works.merc.keryx.app.domain

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import works.merc.keryx.app.core.MeteredSyncMode
import works.merc.keryx.app.core.NetworkCondition

/**
 * How much an automatic cloud sync may do on the current network ([NetworkUsagePolicy.automaticSyncScope]).
 * Ordered from least to most, so `scope >= required` asks whether a scope allows what a deferred
 * sync needs.
 */
enum class AutoSyncScope {
    /** No automatic sync: it is deferred until the network allows more. */
    NONE,

    /**
     * Deltas but no bulk transfer: the sync runs, but stops before any bulk transfer (a base download,
     * a full send, the pre-delta file — see [SyncOutcome.DeferredForBulkTransfer]) and waits for
     * [FULL]. What [MeteredSyncMode.DELTAS_ONLY] allows on a metered network: this is the network's
     * scope, that one the user's setting.
     */
    NO_BULK_TRANSFER,

    /** Everything a sync does (folding aside, which [NetworkUsagePolicy.compactionAllowed] decides). */
    FULL,
}

/**
 * The single decision on which *automatic* network work may run on the current network — shared by
 * every caller (the sync gate in [SyncRepository], the refresh gate in [RefreshCycleRunner], and
 * both UIs through them). Work a person explicitly asked for ([SyncTrigger.MANUAL]) is never subject
 * to it.
 *
 * | | Unrestricted | Metered | Data Saver / Low Data Mode |
 * | --- | --- | --- | --- |
 * | Automatic sync, [MeteredSyncMode.NEVER] | full | deferred | deferred |
 * | Automatic sync, [MeteredSyncMode.DELTAS_ONLY] (default) | full | deltas only | deferred |
 * | Automatic sync, [MeteredSyncMode.ALWAYS] | full | full | deferred |
 * | Automatic feed refresh | runs | runs | skipped |
 * | Folding deltas into a base (any sync) | runs | skipped | skipped |
 */
object NetworkUsagePolicy {
    /**
     * How much an automatic cloud sync may do. Deltas are small, but a sync can still need a bulk
     * transfer (a base to catch up from, a full send when joining, the pre-delta file), so on a
     * metered network the user's [mode] decides between nothing, deltas only and everything; the
     * OS's data-saving mode always stops it.
     */
    fun automaticSyncScope(condition: NetworkCondition, mode: MeteredSyncMode): AutoSyncScope = when {
        condition.dataSaver -> AutoSyncScope.NONE
        !condition.metered -> AutoSyncScope.FULL
        else -> when (mode) {
            MeteredSyncMode.NEVER -> AutoSyncScope.NONE
            MeteredSyncMode.DELTAS_ONLY -> AutoSyncScope.NO_BULK_TRANSFER
            MeteredSyncMode.ALWAYS -> AutoSyncScope.FULL
        }
    }

    /**
     * [automaticSyncScope] as a flow over the live network condition and the user's setting — the
     * one composition both production wiring and tests use, so the gate itself is what gets tested.
     */
    fun automaticSyncScopeFlow(
        condition: Flow<NetworkCondition>,
        mode: Flow<MeteredSyncMode>,
    ): Flow<AutoSyncScope> = combine(condition, mode) { c, m ->
        automaticSyncScope(c, m)
    }.distinctUntilChanged()

    /**
     * Whether the background job that carries a sync deferred for the network must wait for an
     * unmetered network. Unless [mode] is [MeteredSyncMode.ALWAYS], only an unmetered network is sure
     * to let the deferred sync through — under [MeteredSyncMode.DELTAS_ONLY] it may have been
     * deferred for a bulk transfer, which a metered network does not allow; with it, any connection
     * does. Data Saver needs no network type of its own: the OS stops background traffic on a
     * metered network while it is on, and a job that still runs early is deferred again by the sync
     * gate and retried.
     */
    fun deferredSyncNeedsUnmeteredNetwork(mode: MeteredSyncMode): Boolean = mode != MeteredSyncMode.ALWAYS

    /**
     * Whether the unfinished background job for a deferred sync must have its network constraint
     * updated. [pendingNeedsUnmetered] is whether the unfinished job the OS scheduler holds requires
     * an unmetered network, `null` if there is no unfinished job; [needsUnmetered] is what the current
     * setting asks for ([deferredSyncNeedsUnmeteredNetwork]).
     *
     * An unfinished job's constraint is always brought in line with the current setting, whatever the
     * deferral flag says and whichever process enqueued the job — so a job left by an earlier process
     * follows a setting changed in a later one. With no job there is nothing to update: a job is
     * created only when a sync is deferred.
     */
    fun deferredSyncJobNeedsUpdate(pendingNeedsUnmetered: Boolean?, needsUnmetered: Boolean): Boolean =
        pendingNeedsUnmetered != null && pendingNeedsUnmetered != needsUnmetered

    /**
     * Whether an automatic feed refresh may run. Feed fetches are conditional requests and usually
     * small, so a metered network alone does not stop them — only the OS's data-saving mode does.
     */
    fun automaticRefreshAllowed(condition: NetworkCondition): Boolean = !condition.dataSaver

    /**
     * Whether a sync may fold deltas into a new base ("Bases and Garbage Collection" in
     * sync-architecture.md). A fold downloads and uploads a whole base, which nothing is waiting for —
     * any later sync on another network can do it — so it is skipped on a metered network even for a
     * manual sync and even with [MeteredSyncMode.ALWAYS].
     */
    fun compactionAllowed(condition: NetworkCondition): Boolean = !condition.metered && !condition.dataSaver

    /** [compactionAllowed] as a flow over the live network condition. */
    fun compactionAllowedFlow(condition: Flow<NetworkCondition>): Flow<Boolean> =
        condition.map(::compactionAllowed).distinctUntilChanged()
}
