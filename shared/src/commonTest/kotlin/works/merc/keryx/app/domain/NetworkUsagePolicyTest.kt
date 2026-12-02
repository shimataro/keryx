package works.merc.keryx.app.domain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.MeteredSyncMode
import works.merc.keryx.app.core.NetworkCondition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NetworkUsagePolicyTest {

    private val unrestricted = NetworkCondition(metered = false, dataSaver = false)
    private val metered = NetworkCondition(metered = true, dataSaver = false)
    private val meteredDataSaver = NetworkCondition(metered = true, dataSaver = true)

    // iOS Low Data Mode can be set on a Wi-Fi network, so data saving without metering is real there.
    private val unmeteredDataSaver = NetworkCondition(metered = false, dataSaver = true)

    @Test
    fun automaticSyncRunsFullyOnAnUnrestrictedNetworkWhateverTheSetting() {
        for (mode in MeteredSyncMode.entries) {
            assertEquals(AutoSyncScope.FULL, NetworkUsagePolicy.automaticSyncScope(unrestricted, mode))
        }
    }

    @Test
    fun automaticSyncOnAMeteredNetworkFollowsTheSetting() {
        assertEquals(AutoSyncScope.NONE, NetworkUsagePolicy.automaticSyncScope(metered, MeteredSyncMode.NEVER))
        assertEquals(AutoSyncScope.NO_BULK_TRANSFER, NetworkUsagePolicy.automaticSyncScope(metered, MeteredSyncMode.DELTAS_ONLY))
        assertEquals(AutoSyncScope.FULL, NetworkUsagePolicy.automaticSyncScope(metered, MeteredSyncMode.ALWAYS))
    }

    @Test
    fun automaticSyncNeverRunsWhileDataSaverIsOn() {
        for (condition in listOf(meteredDataSaver, unmeteredDataSaver)) {
            for (mode in MeteredSyncMode.entries) {
                assertEquals(AutoSyncScope.NONE, NetworkUsagePolicy.automaticSyncScope(condition, mode))
            }
        }
    }

    @Test
    fun automaticRefreshStopsOnlyForDataSaver() {
        assertEquals(true, NetworkUsagePolicy.automaticRefreshAllowed(unrestricted))
        assertEquals(true, NetworkUsagePolicy.automaticRefreshAllowed(metered))
        assertEquals(false, NetworkUsagePolicy.automaticRefreshAllowed(meteredDataSaver))
        assertEquals(false, NetworkUsagePolicy.automaticRefreshAllowed(unmeteredDataSaver))
    }

    @Test
    fun unrestrictedConstantIsNeitherMeteredNorSaving() {
        assertEquals(unrestricted, NetworkCondition.UNRESTRICTED)
    }

    @Test
    fun syncGateFlowFollowsBothTheNetworkAndTheSetting() = runTest {
        val condition = MutableStateFlow(metered)
        val mode = MutableStateFlow(MeteredSyncMode.NEVER)
        val gate = NetworkUsagePolicy.automaticSyncScopeFlow(condition, mode)

        assertEquals(AutoSyncScope.NONE, gate.first())
        mode.value = MeteredSyncMode.DELTAS_ONLY
        assertEquals(AutoSyncScope.NO_BULK_TRANSFER, gate.first())
        mode.value = MeteredSyncMode.ALWAYS
        assertEquals(AutoSyncScope.FULL, gate.first())
        condition.value = meteredDataSaver
        assertEquals(AutoSyncScope.NONE, gate.first())
        condition.value = unrestricted
        assertEquals(AutoSyncScope.FULL, gate.first())
    }

    @Test
    fun conditionFromAnUnmeteredNetworkIgnoresTheDataSaverSwitch() {
        assertEquals(NetworkCondition.UNRESTRICTED, NetworkCondition.of(unmetered = true, dataSaverRequested = true))
        assertEquals(NetworkCondition.UNRESTRICTED, NetworkCondition.of(unmetered = true, dataSaverRequested = false))
    }

    @Test
    fun conditionFromAMeteredNetworkCarriesTheDataSaverSwitch() {
        assertEquals(metered, NetworkCondition.of(unmetered = false, dataSaverRequested = false))
        assertEquals(meteredDataSaver, NetworkCondition.of(unmetered = false, dataSaverRequested = true))
    }

    @Test
    fun deferredSyncJobWaitsForAnUnmeteredNetworkUnlessEverythingMayRunOnMetered() {
        assertEquals(true, NetworkUsagePolicy.deferredSyncNeedsUnmeteredNetwork(MeteredSyncMode.NEVER))
        assertEquals(true, NetworkUsagePolicy.deferredSyncNeedsUnmeteredNetwork(MeteredSyncMode.DELTAS_ONLY))
        assertEquals(false, NetworkUsagePolicy.deferredSyncNeedsUnmeteredNetwork(MeteredSyncMode.ALWAYS))
    }

    /**
     * The pending deferred-sync job may have been enqueued by an earlier process, so its constraint is
     * read from the job itself rather than remembered by this process.
     */
    @Test
    fun aPendingDeferredSyncJobIsUpdatedOnlyWhenItsConstraintDiffersFromTheSetting() {
        // No unfinished job: there is nothing to update.
        assertFalse(NetworkUsagePolicy.deferredSyncJobNeedsUpdate(pendingNeedsUnmetered = null, needsUnmetered = true))
        assertFalse(NetworkUsagePolicy.deferredSyncJobNeedsUpdate(pendingNeedsUnmetered = null, needsUnmetered = false))
        // The pending job already has the constraint the setting asks for: it stays.
        assertFalse(NetworkUsagePolicy.deferredSyncJobNeedsUpdate(pendingNeedsUnmetered = true, needsUnmetered = true))
        assertFalse(NetworkUsagePolicy.deferredSyncJobNeedsUpdate(pendingNeedsUnmetered = false, needsUnmetered = false))
        // The setting moved the constraint either way: the job follows it.
        assertTrue(NetworkUsagePolicy.deferredSyncJobNeedsUpdate(pendingNeedsUnmetered = true, needsUnmetered = false))
        assertTrue(NetworkUsagePolicy.deferredSyncJobNeedsUpdate(pendingNeedsUnmetered = false, needsUnmetered = true))
    }

    @Test
    fun scopesAreOrderedFromLeastToMost() {
        assertTrue(AutoSyncScope.NONE < AutoSyncScope.NO_BULK_TRANSFER)
        assertTrue(AutoSyncScope.NO_BULK_TRANSFER < AutoSyncScope.FULL)
    }
}
