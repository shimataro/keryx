package works.merc.keryx.app.domain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import works.merc.keryx.app.core.KS_DOWNLOAD_FAILURES_IN_ROW
import works.merc.keryx.app.core.KeryxException
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_FORMAT
import works.merc.keryx.app.core.SYNC_POINTER_FORMAT_EARLIER
import works.merc.keryx.app.core.SYNC_STATE_KS_DEPARTURE_COPIES
import works.merc.keryx.app.core.SYNC_STATE_KS_POINTER
import works.merc.keryx.app.core.SYNC_STATE_KS_TRAILING_RECEIVE
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.platform.FileIO

internal sealed interface SyncCloudPointer {
    data object Absent : SyncCloudPointer
    /**
     * The pointer at [rev] names [generation]; [created] when it carries `"created":true` — written where no
     * pointer was in place, not over another one by a reset or self-repair ([SyncPointer]) — and [replaced], what
     * its `"replaced"` says of the generation a reset's write replaced (a self-repair's always says `null`).
     */
    data class Present(
        val generation: String,
        val rev: String,
        val created: Boolean = false,
        val replaced: SyncPointer.Replaced = SyncPointer.Replaced.Absent,
        /** The pointer's `format`, [SYNC_POINTER_FORMAT] or [SYNC_POINTER_FORMAT_EARLIER] ([SyncPointer.Parsed]). */
        val format: Long = SYNC_POINTER_FORMAT,
        /**
         * Whether [created] and [replaced] were read from the pointer itself (or this device's record of its own
         * creation); `false` when its download was skipped for an unchanged revision, so they are the defaults.
         */
        val fieldsRead: Boolean = true,
        /** The earlier resets' discards the pointer carries (`"discarded"`, [SyncPointer]); empty unless [fieldsRead]. */
        val discarded: List<SyncPointer.Discard> = emptyList(),
    ) : SyncCloudPointer {
        /** Whether [generation] is an earlier build's, which this build moves from ([DeltaSync.moveFromEarlierFormat]). */
        val earlierFormat: Boolean get() = format < SYNC_POINTER_FORMAT

        /** The generation [replaced] names as the one a reset discarded, or `null` for none. */
        val replacedGeneration: String? get() = (replaced as? SyncPointer.Replaced.Generation)?.generation

        /**
         * Every discard this pointer records — [discarded], and the generation [replaced] names with [generation] —
         * which a write replacing it writes as its own `"discarded"` ([SyncPointer.discardsToCarry]).
         */
        val discardsToCarry: List<SyncPointer.Discard> get() = SyncPointer.discardsToCarry(generation, replaced, discarded)

        /**
         * Whether a device leaving [own], a generation of its own, for this pointer receives from [own] first: the
         * pointer was [created] where none was in place, or it replaced a generation other than [own] — or one
         * its writer could not tell. A write that created a pointer removed meanwhile, or (Google Drive) overwrote
         * another device's, replaced a generation its writer never saw, so only a pointer whose `"replaced"` names
         * [own] — or an earlier build's reset with no such field — retired [own] by a reset.
         */
        fun leavesAfterReceiving(own: String): Boolean = created || when (replaced) {
            SyncPointer.Replaced.Absent -> false
            is SyncPointer.Replaced.Generation -> replaced.generation != own
            SyncPointer.Replaced.Unknown -> true
        }
    }
}

/**
 * The current generation's files, deduplicated by name (Drive can list a name twice), with the revisions of
 * every entry the listing shows per name ([revs], duplicates included — the copies of one name Google Drive can
 * hold, which the deduplication keeps one of, and which tell whether a file whose download failed is gone,
 * [DeltaSync.lookUpCopies]), the names of the retired generations' files and archives the same listing showed old enough to delete
 * ([doomed], see [StaleCloudFiles.deletable]), and whether the generation the pointer names must not be
 * current ([currentRetired]: the listing shows its retirement marker, or this device lost the pointer write for
 * it) — which [DeltaSync.syncAttempt] repairs by replacing it — and, for every generation this device still receives from
 * ([SYNC_STATE_KS_TRAILING_RECEIVE]), its files the same listing shows ([trailing]); and whether it shows the
 * pointer with more than one revision ([duplicatePointer], see [DeltaSync.deleteDuplicatePointers]).
 *
 * [copies] holds every listing entry of each listed delta, duplicates included, for its server-side times
 * ([seen], and garbage collection's age check, [listedCopiesOldEnough]); [baseCopies] the same for each listed segment and
 * base, for the age garbage collection requires of a base it deletes a delta on the account of; [serverNow] is the
 * server's time of the listing ([listingServerNow]), which a fold dates its base by — `null` when unknown.
 */
internal class SyncListing(
    val deltas: Map<TransportFileName, CloudFileEntry>,
    val bases: MutableMap<TransportFileName, CloudFileEntry>,
    val doomed: List<String>,
    val currentRetired: Boolean,
    val copies: Map<TransportFileName, List<CloudFileEntry>>,
    val serverNow: Long?,
    val trailing: Map<String, TrailingFiles> = emptyMap(),
    val duplicatePointer: Boolean = false,
    val revs: Map<TransportFileName, Set<String>> = emptyMap(),
    val baseCopies: Map<TransportFileName, List<CloudFileEntry>> = emptyMap(),
    /**
     * The orphaned generations this listing shows ([DeltaSync.orphanedGenerations]) that this device does not receive from
     * yet: [DeltaSync.syncAttempt] records each for the trailing receive before receiving, and [trailing] already holds their
     * files.
     */
    val orphans: Set<String> = emptySet(),
    /**
     * Whether the generation was retired so long ago that its files are deleted by now
     * ([StaleCloudFiles.retiredForGracePeriod]): that this listing shows none of them then hides nothing.
     */
    val currentFilesMayBeGone: Boolean = false,
    /** The body files the listing shows, whichever generation's rows name them. */
    val bodyFiles: Map<BodyFileName, CloudFileEntry> = emptyMap(),
    /** Every listing entry of each of them, for garbage collection's age check. */
    val bodyCopies: Map<BodyFileName, List<CloudFileEntry>> = emptyMap(),
    /** The body files a listed marker says are unusable ([DeltaSync.markUnusable]), listed themselves or not, with the marker's entries. */
    val unusableBodies: Map<BodyFileName, List<CloudFileEntry>> = emptyMap(),
    /** Those this device found damaged itself, marked or not; a file found so in this sync is added at once. */
    val damagedBodies: MutableSet<BodyFileName> = mutableSetOf(),
    /** Whether the listing shows a transport file of any generation but this one. */
    val otherGenerations: Boolean = false,
    /** The generation's segments the listing shows, deduplicated as [bases]. */
    val segments: Map<TransportFileName, CloudFileEntry> = emptyMap(),
    /** When it was asked for, by this device's clock ([DeltaSync.mayNameBodyFiles]); long ago where nothing is named by it. */
    val listedAt: Long = 0L,
) {
    val deltaNames: MutableSet<TransportFileName> = deltas.keys.toMutableSet()

    /** The body files not to be relied on: marked, or found damaged here. */
    fun isUnusable(file: BodyFileName): Boolean = file in unusableBodies || file in damagedBodies

    /** Whether every segment [base] names is listed as it was uploaded, so that the base holds what it covers. */
    fun isWhole(base: BaseCoverage): Boolean =
        base.parts.all { (name, size) -> TransportFileName.parseSegment(name)?.let { segments[it]?.size } == size }

    /**
     * Whether every body file [base] has texts in is listed as it was uploaded: a base with one of unknown size is not. One
     * that is unusable ([isUnusable]) counts as missing, since a delta may hold the only good copy of a text in it, until this device has
     * put into others what could be had of it ([replaced]).
     */
    fun hasBodies(base: BaseCoverage, replaced: Set<BodyFileName>): Boolean = base.bodyFiles.all { (name, size) ->
        val file = BodyFileName.parse(name)
        size > 0 && file != null && bodyFiles[file]?.size == size && (!isUnusable(file) || file in replaced)
    }

    /**
     * What this listing shows of the delta [name], for [BaseCoverage.covers]: its listed copies' server-side
     * modification time. A delta added to [deltaNames] after the listing (this sync's own send) is taken as listed
     * with an unknown time — it is in the cloud, and its server time is not known yet — so no base's vector implies
     * it on the device-time rules alone (a resumed send's old creation time, say); only a name neither listed nor
     * sent is [ServerSeen.Unlisted].
     */
    fun seen(name: TransportFileName): ServerSeen =
        copies[name]?.let(ServerSeen::ofCopies) ?: if (name in deltaNames) ServerSeen.Listed(null) else ServerSeen.Unlisted
}

/**
 * A generation this device left and still receives from ([DeltaSync.receiveTrailing]): its files a listing shows,
 * deduplicated as [SyncListing]'s, the revisions of every entry the listing shows per name ([revs], duplicates included —
 * the copies of one name Google Drive can hold, which the deduplication keeps one of), and whether that listing lets
 * its files be deleted ([StaleCloudFiles.generationMayGo]), which is what ends the trailing receive. [copies]: every
 * listing entry of each listed delta, as [SyncListing.copies]. [markable]: the listing shows no retirement marker of this
 * build's form for the generation, and one of its files is older than the pointer this sync read, by the server's
 * clock ([DeltaSync.generationsPredatingPointer]) — so once every listed file has been received, this device places its receipt
 * marker ([DeltaSync.markReceivedGenerations]); [covered]: the receipt markers that count already name every file the listing
 * shows of it ([StaleCloudFiles.receiptCoverage]), so this device places none.
 */
internal class TrailingFiles(
    val deltas: Map<TransportFileName, CloudFileEntry>,
    val bases: Map<TransportFileName, CloudFileEntry>,
    val mayGo: Boolean,
    val copies: Map<TransportFileName, List<CloudFileEntry>>,
    val revs: Map<TransportFileName, Set<String>> = emptyMap(),
    val markable: Boolean = false,
    val covered: Boolean = false,
    val segments: Map<TransportFileName, CloudFileEntry> = emptyMap(),
) {
    /** The files to receive. Not the segments: they are received as part of the bases that name them. */
    val names: Set<String> get() = (deltas.keys + bases.keys).mapTo(mutableSetOf()) { it.fileName }
}

/**
 * What a receive before leaving ([DeltaSync.receiveBeforeLeaving]) leaves for the join to record for the trailing receive
 * ([DeltaSync.join]): the names of the generation's listed files it settled ([seen]), and, for every listed file it did not
 * settle, the revisions of every listing entry of its name and of every copy of it a download's fallback by name
 * reached or a failed download's lookup by name found during the receives before leaving the generation — this
 * attempt's or an earlier one's ([unsettled],
 * [SYNC_STATE_KS_DEPARTURE_COPIES]) — what
 * tells, while later listings omit the file, whether it is gone ([TrailingReceiveRecord.Record.known],
 * [DeltaSync.endTrailingIfDone]). A file the departure copies record as awaiting an update
 * ([TrailingReceiveRecord.DepartureCopies.pending] — moved there by the join that rejoined the generation) that the
 * receive did not settle and `sync_applied` does not hold is in [pending] instead, with its version and those
 * revisions (possibly none), whether or not the listing shows it, so the join records it as awaiting an update again
 * ([TrailingReceiveRecord.Record.pending]).
 */
internal class LeftFiles(
    val seen: Set<String>,
    val unsettled: Map<String, Set<String>>,
    val pending: Map<String, TrailingReceiveRecord.PendingFile> = emptyMap(),
)

/**
 * What this device has merged — `sync_applied`, the delta seqs among it and the cursor per device —
 * as both a receive (which bases to fetch) and the cache prune (which bases to keep) read it, so the
 * two can never disagree on whether a base is still needed.
 */
internal class MergedState(
    val applied: Set<String>,
    val appliedSeqs: Set<Pair<String, Long>>,
    val cursor: Map<String, Long>,
) {
    /**
     * Whether [base] covers something this device has not merged. A delta a base names explicitly
     * is merged only if its own name is in `sync_applied`: the cursor proves only that *some* file of
     * each (device, seq) was merged, and a clone's duplicate of a seq below it is a different file
     * whose changes may be nowhere else. A base that vouches only by name ([BaseCoverage.nameOnly]) lacks
     * something until its own name is in `sync_applied`: what its vector holds is merged only with the base itself.
     */
    fun lacks(base: BaseCoverage): Boolean =
        (base.nameOnly && base.name !in applied) ||
            base.vector.any { (device, seq) ->
            val from = cursor[device] ?: 0L
            seq > from && ((from + 1)..seq).any { (device to it) !in appliedSeqs }
        } || base.covered.keys.mapNotNull(TransportFileName::parse).any { it.fileName !in applied }
}

/**
 * Validated files downloaded during one sync, by name, so a fold does not download them twice.
 * These are the unpacked copies, gone with the attempt; the downloads themselves stay in
 * [DeltaSync.syncCacheDir] until merged, for the next sync to reuse.
 */
internal class SyncDownloads(private val tempDir: String, private val prefix: String = "ks-in") {
    private val paths = mutableMapOf<String, String>()
    private var counter = 0

    fun pathFor(name: TransportFileName): String? = paths[name.fileName]

    fun newPath(): String = FileIO.join(tempDir, "$prefix-${counter++}.db")

    fun record(name: TransportFileName, path: String) {
        paths[name.fileName] = path
    }

    /** Removes the file recorded for [name], once nothing needs it any more; best effort, as [deleteAllBestEffort]. */
    fun discard(name: TransportFileName) {
        paths.remove(name.fileName)?.let(::deleteDbBestEffort)
    }

    /**
     * Removes every recorded file, best effort: each is tried on its own, and a failure is logged, never thrown, so
     * the rest are still removed and the caller's own outcome stands ([deleteDbBestEffort]).
     */
    fun deleteAllBestEffort() {
        for (path in paths.values) deleteDbBestEffort(path)
        paths.clear()
    }
}

/**
 * A pointer creation whose outcome is unknown, as `ks_pointer_pending` holds it
 * (`<reserved>|<1 or 0>|<replaced>|<format>`): the reservation it was made under, whether the pointer carried
 * `"created":true`, what it carried as `"replaced"` — `-` for no such field, `null` for JSON `null`, else the
 * generation id — and its `format`. A record without the last field was made by an earlier build, whose pointers
 * are of [SYNC_POINTER_FORMAT_EARLIER]: settling it writes that format, so the generation it names is moved from
 * as an earlier build's.
 */
internal class PendingCreation(val reserved: String, val created: Boolean, val replaced: SyncPointer.Replaced, val format: Long) {
    fun encode(): String {
        val replacedToken = when (replaced) {
            SyncPointer.Replaced.Absent -> NO_REPLACED
            SyncPointer.Replaced.Unknown -> UNKNOWN_REPLACED
            is SyncPointer.Replaced.Generation -> replaced.generation
        }
        return "$reserved|${if (created) 1 else 0}|$replacedToken|$format"
    }

    companion object {
        private const val NO_REPLACED = "-"
        private const val UNKNOWN_REPLACED = "null"

        private val FORMAT_TOKEN = Regex("^[0-9]{1,3}$")

        fun decode(record: String): PendingCreation? {
            // The format field, which an earlier build's record lacks (its last field, `replaced`, is never digits).
            val formatAt = record.lastIndexOf('|')
            val formatToken = if (formatAt > 0) record.substring(formatAt + 1) else ""
            val (value, format) = if (FORMAT_TOKEN.matches(formatToken)) {
                record.substring(0, formatAt) to formatToken.toLong()
            } else {
                record to SYNC_POINTER_FORMAT_EARLIER
            }
            if (format != SYNC_POINTER_FORMAT && format != SYNC_POINTER_FORMAT_EARLIER) return null
            val replacedAt = value.lastIndexOf('|')
            if (replacedAt <= 0) return null
            val createdAt = value.lastIndexOf('|', replacedAt - 1)
            if (createdAt <= 0) return null
            val created = when (value.substring(createdAt + 1, replacedAt)) {
                "1" -> true
                "0" -> false
                else -> return null
            }
            val replaced = when (val token = value.substring(replacedAt + 1)) {
                NO_REPLACED -> SyncPointer.Replaced.Absent
                UNKNOWN_REPLACED -> SyncPointer.Replaced.Unknown
                else -> SyncPointer.Replaced.Generation(token.takeIf(TransportFileName::isSyncId) ?: return null)
            }
            return PendingCreation(value.substring(0, createdAt), created, replaced, format)
        }
    }
}

/** This build's record of the pointer naming a generation ([SYNC_STATE_KS_POINTER]). */
internal class PointerRecord(val format: Long, val generation: String, val rev: String?) {
    fun encode(): String = "$format|$generation|${rev.orEmpty()}"

    companion object {
        fun decode(raw: String?): PointerRecord? {
            val parts = raw?.split('|', limit = 3)?.takeIf { it.size == 3 } ?: return null
            val format = parts[0].toLongOrNull() ?: return null
            if (!TransportFileName.isSyncId(parts[1])) return null
            return PointerRecord(format, parts[1], parts[2].takeIf { it.isNotEmpty() })
        }
    }
}

/**
 * The files a receive could not download, which it goes on without ([DeltaSync.receiveBeforeLeaving], [DeltaSync.receiveTrailingFrom]).
 * [earlier] is what former syncs recorded: a file that failed before is tried after the others, the one that failed in the
 * most syncs last, so whichever files cannot be had, every other is reached in some sync. Once too many downloads have failed
 * in a row ([stopped]) — the connection is gone, most likely — the rest are not tried; a failure of one of [unobtainable],
 * which is to be expected, does not count towards that.
 */
internal class ReceiveFailures(earlier: Map<String, FailedDownloads.Failure>, private val unobtainable: Set<String> = emptySet()) {
    val order: Comparator<TransportFileName> =
        compareBy<TransportFileName> { earlier[it.fileName]?.syncs ?: 0 }.thenBy { it.fileName }

    /** The files whose download failed, with the failure. */
    val failed = mutableMapOf<TransportFileName, KeryxException>()

    /** The files not tried, since the receive had [stopped]. */
    val untried = mutableSetOf<TransportFileName>()

    /** Counted on the downloads' own coroutines, several at a time. */
    private val inRow = MutableStateFlow(0)

    val stopped: Boolean get() = inRow.value >= KS_DOWNLOAD_FAILURES_IN_ROW
    val any: Boolean get() = failed.isNotEmpty() || untried.isNotEmpty()

    fun count(name: TransportFileName, fetched: Result<*>) {
        when {
            fetched is Result.Ok -> inRow.value = 0
            name.fileName !in unobtainable -> inRow.update { it + 1 }
        }
    }

    /** Notes [fetched] as [name]'s failed download, if it is one ([FailedDownloads.counts]). */
    fun takes(name: TransportFileName, fetched: Result<*>): Boolean {
        val failure = (fetched as? Result.Err)?.exception ?: return false
        if (!FailedDownloads.counts(failure)) return false
        failed[name] = failure
        return true
    }
}
