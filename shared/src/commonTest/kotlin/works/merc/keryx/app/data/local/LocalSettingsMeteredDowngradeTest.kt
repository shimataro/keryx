package works.merc.keryx.app.data.local

import works.merc.keryx.app.core.MeteredSyncMode
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.FileIO
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A build older than the three-way setting rewrites `local_settings.json` without `meteredSyncMode`
 * (it does not know the key), leaving only the legacy switch. Upgrading again must not turn the
 * user's "never" into the default.
 */
class LocalSettingsMeteredDowngradeTest {
    private val dir = FileIO.join(AppDirs.tempDir(), "settings-downgrade-test-${Random.nextInt()}")
    private val store = LocalSettingsStore(dirOverride = dir)
    private val file get() = FileIO.join(dir, "local_settings.json")

    @AfterTest
    fun cleanup() {
        FileIO.delete(file)
    }

    @Test
    fun neverSurvivesAnOlderBuildRewritingTheFile() {
        store.save(LocalSettings().withMeteredSyncMode(MeteredSyncMode.NEVER))
        assertEquals(MeteredSyncMode.NEVER, store.load().effectiveMeteredSyncMode)

        // What the older build writes back: every key it knows, and not meteredSyncMode.
        val rewritten = checkNotNull(FileIO.readText(file)).lines().filterNot { it.contains("\"meteredSyncMode\"") }.joinToString("\n")
        FileIO.writeText(file, rewritten)

        assertEquals(MeteredSyncMode.NEVER, store.load().effectiveMeteredSyncMode)
    }
}
