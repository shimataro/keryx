package works.merc.keryx.app.domain

import kotlin.test.Test

/**
 * [SyncSimulationTest]'s random operations on devices whose clocks are apart, with clones, and with listings that miss
 * files.
 *
 * A class of its own only to share the time out: these runs take about half of the simulation's, Gradle hands the test
 * classes, in order of name, to its two JVMs (`maxParallelForks`) by turns, and a class is never split. Named so that it
 * comes right before [SyncSimulationTest], the two always run in different JVMs.
 */
class SyncSimulationFaultTest {

    private val simulation = SyncSimulationTest()

    /**
     * The random operations with every device on a clock of its own, offset from the shared time by up to half a
     * day (see `Sim.offsets`), so stamps from different devices interleave out of real-time order and
     * cross-device ties become possible. The oracle breaks a stamp tie exactly as the merge does.
     */
    @Test
    fun devicesConvergeUnderRandomOperationsWithSkewedClocks() {
        for (seed in listOf(11, 23, 37, 101, 202)) simulation.runSimulation(seed, operations = 400, skew = SyncSimulationTest.Skew.HOURS)
    }

    /**
     * The same, with the devices' clocks days apart (see `Sim.offsets`) — further than the grace period between the
     * fastest and the slowest — so a delta's creation time can be days off the server's when it is written: no change
     * may be lost to garbage collection or to a vector implying a delta it never folded.
     */
    @Test
    fun devicesConvergeUnderRandomOperationsWithClocksDaysApart() {
        for (seed in listOf(11, 12, 23, 37, 101, 202)) simulation.runSimulation(seed, operations = 400, skew = SyncSimulationTest.Skew.DAYS)
    }

    /**
     * The same, with clones and listings that miss files: now and then a device's database is copied and the copy,
     * whose listing shows nothing written so far, makes a change, syncs once and is never seen again — its delta a
     * duplicate of a `(device, seq)` the original also writes — and now and then a sync's listing leaves out a random
     * part of the transport files, the bases folding them included. No change may be lost (transport format 4's
     * chained vectors, "Bases and Garbage Collection" in `docs/sync-architecture.md`).
     */
    @Test
    fun devicesConvergeWithClonesAndListingsThatMissFiles() {
        for (seed in listOf(11, 23, 37)) simulation.runSimulation(seed, operations = 400, clonesAndGaps = true)
    }

    /**
     * The clones and gaps, with what a clone sent disappearing from the storage once one device has merged it: the original goes
     * on to write a delta of the same number, which folds and vectors must not take for the lost one. That one device still has
     * the change, so after some weeks of use every one of them has it.
     */
    @Test
    fun devicesConvergeAlthoughTheDeltasOfClonesAreLost() {
        for (seed in listOf(11, 23, 37)) simulation.runSimulation(seed, operations = 400, clonesAndGaps = true, clonesDeltasLost = true)
    }

    /**
     * The same, on a storage that does not keep its word: bases and segments disappear, body files change without changing
     * their size, and from the reset on one delta is listed but never delivered. The devices hold among them everything there
     * was, so after some weeks of use every one of them has it.
     */
    @Test
    fun devicesConvergeAlthoughTheStorageLosesDamagesAndRefusesFiles() {
        for (seed in listOf(11, 23, 37)) simulation.runWithStorageFaults(seed)
    }
}
