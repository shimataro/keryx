package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS

class MergedEvidenceTest {
    private val g = "11111111-1111-1111-1111-111111111111"
    private val x = "22222222-2222-2222-2222-222222222222"
    private val unlisted: (TransportFileName) -> ServerSeen = { ServerSeen.Unlisted }

    private fun delta(seq: Long, hash: Char) = TransportFileName(g, TransportFileKind.DELTA, x, seq, 1, "$hash".repeat(32)).fileName

    private fun base(number: Long, head: VectorHead, seen: Set<String> = emptySet(), checkpoints: Set<VectorHead> = emptySet()) = BaseCoverage(
        name = TransportFileName(g, TransportFileKind.BASE, x, number, number, "b".repeat(32)).fileName,
        vector = mapOf(head.device to head.seq), chains = mapOf(head.device to head.chain), covered = emptyMap(), forks = emptySet(),
        seen = seen.mapTo(mutableSetOf()) { SeenCopy(x, TransportFileName.parse(it)!!.number, it, head.chain) },
        checkpoints = checkpoints, createdAt = number,
    )

    private fun head(seq: Long, chain: Char) = VectorHead(x, seq, "$chain".repeat(64))
    private val mine = delta(1, 'a')
    private val first = base(1, head(1, '1'), seen = setOf(mine))

    @Test
    fun aDeltaIsSettledByItsNameOnlyAndStaysSo() {
        val byVector = MergedEvidence().follow(listOf(base(1, head(1, '2'), seen = setOf(delta(1, 'c')))), setOf(mine), unlisted)
        assertEquals(MergedEvidence(), byVector)

        val named = MergedEvidence().follow(listOf(first), setOf(mine), unlisted)
        assertEquals(setOf(mine), named.settled)
        assertEquals(listOf(first.name), named.bases.map { it.name })

        val next = base(2, head(2, '3'), checkpoints = setOf(head(1, '1')))
        assertEquals(setOf(mine), named.follow(listOf(next), setOf(mine), unlisted).settled, "though no base names it any more")
    }

    @Test
    fun aBaseThatIsGoneGivesWayOnlyToOneThatFoldedIt() {
        val record = MergedEvidence().plus(listOf(first))
        val next = base(2, head(2, '3'), checkpoints = setOf(head(1, '1')))
        assertEquals(listOf(next.name), record.follow(listOf(first, next), emptySet(), unlisted).bases.map { it.name }, "the latest is enough")
        assertEquals(listOf(next.name), record.follow(listOf(next), emptySet(), unlisted).bases.map { it.name })

        val stranger = base(2, head(2, '3'))
        val kept = record.follow(listOf(stranger), emptySet(), unlisted)
        assertEquals(setOf(first.name), kept.gone(setOf(stranger.name)), "its vector reaches as far, but on another chain")
    }

    /** Gone along with those that replaced it, a base is followed over them: the record tells by itself. */
    @Test
    fun aBaseIsFollowedOverOthersThatAreGoneToo() {
        val second = base(2, head(2, '3'), checkpoints = setOf(head(1, '1')))
        val third = base(3, head(3, '4'), checkpoints = setOf(head(2, '3')))
        val record = MergedEvidence().plus(listOf(first, second)).follow(listOf(third), emptySet(), unlisted)
        assertEquals(listOf(third.name), record.bases.map { it.name })
    }

    /** A delta the base gone only names is on none of its chains: that a later vector reaches its number says nothing of it. */
    @Test
    fun aBaseGivesWayOnlyToOneNamingWhatItNames() {
        val other = "33333333-3333-3333-3333-333333333333"
        val lost = TransportFileName(g, TransportFileKind.DELTA, other, 1, 1, "a".repeat(32)).fileName
        val naming = first.copy(covered = mapOf(lost to 0L))
        val later = base(2, head(2, '3'), checkpoints = setOf(head(1, '1'))).let {
            it.copy(vector = it.vector + (other to 1L), chains = it.chains + (other to "5".repeat(64)), createdAt = KS_DELTA_GRACE_MS + 2)
        }
        assertTrue(later.dominates(naming, unlisted), "what garbage collection goes by")
        val record = MergedEvidence().follow(listOf(naming), setOf(lost), unlisted)
        assertEquals(setOf(naming.name), record.follow(listOf(later), setOf(lost), unlisted).gone(setOf(later.name)))
        val alsoNaming = later.copy(covered = mapOf(lost to 0L))
        assertEquals(emptySet(), record.follow(listOf(alsoNaming), setOf(lost), unlisted).gone(setOf(later.name)))
    }

    /** A chain value names the copies before it: one that comes out of the delta itself shows it was folded, though no base names it now. */
    @Test
    fun aDeltaIsShownFoldedByTheChainItIsOn() {
        val (second, twin, third) = Triple(delta(2, 'b'), delta(2, 'c'), delta(3, 'd'))
        fun at(vararg names: String) = names.fold(first.heads.single()) { h, name -> VectorHead(x, h.seq + 1, TransportChain.next(h.chain, name)) }
        val naming = first.copy(covered = mapOf(second to 0L), vector = mapOf(x to 1L))
        fun later(through: String) = at(through, third).let { end ->
            base(2, end, checkpoints = setOf(head(1, '1'))).copy(seen = setOf(SeenCopy(x, 3, third, end.chain)), createdAt = KS_DELTA_GRACE_MS + 2)
        }
        val record = MergedEvidence().plus(listOf(naming))
        assertEquals(listOf(later(second).name), record.follow(listOf(later(second)), emptySet(), unlisted).bases.map { it.name })
        assertTrue(later(twin).dominates(naming, unlisted))
        assertEquals(setOf(naming.name), record.follow(listOf(later(twin)), emptySet(), unlisted).gone(setOf(later(twin).name)))
    }

    @Test
    fun whatIsOfAnotherGenerationIsLeftBehind() {
        val record = MergedEvidence(settled = setOf(mine)).plus(listOf(first))
        assertEquals(record, record.of(g))
        assertEquals(MergedEvidence(), record.of(x))
    }

    @Test
    fun aRecordIsReadBackAndAnUnreadableOneIsBroken() {
        val record = MergedEvidence(settled = setOf(mine)).plus(listOf(first))
        assertEquals(record, MergedEvidence.decode(record.encode()))
        assertEquals(MergedEvidence(), MergedEvidence.decode(null))
        for (text in listOf("{", "{\"bases\":1}")) assertTrue(MergedEvidence.decode(text).broken, text)
    }
}
