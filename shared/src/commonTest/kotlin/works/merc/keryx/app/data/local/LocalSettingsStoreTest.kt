package works.merc.keryx.app.data.local

import works.merc.keryx.app.core.MeteredSyncMode
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.FileIO
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalSettingsStoreTest {
    private val dir = FileIO.join(AppDirs.tempDir(), "settings-test-${Random.nextInt()}")
    private val store = LocalSettingsStore(dirOverride = dir)

    @AfterTest
    fun cleanup() {
        FileIO.delete(FileIO.join(dir, "local_settings.json"))
    }

    @Test
    fun defaultsWhenNoFile() {
        assertFalse(store.isSetupComplete())
        val s = store.load()
        assertEquals("system", s.themeMode)
        assertEquals(30, s.refreshIntervalMinutes)
    }

    @Test
    fun savesAndLoadsRoundTrip() {
        store.save(LocalSettings(themeMode = "dark", refreshIntervalMinutes = 60, cloudStorageType = "dropbox"))
        assertTrue(store.isSetupComplete())
        val s = store.load()
        assertEquals("dark", s.themeMode)
        assertEquals(60, s.refreshIntervalMinutes)
        assertEquals("dropbox", s.cloudStorageType)
    }

    /** A save replaces the file in one step, so one that fails leaves what was there. */
    @Test
    fun aFailedSaveKeepsThePreviousSettings() {
        store.save(LocalSettings(themeMode = "dark"))
        val blocker = FileIO.join(dir, "local_settings.json.part")
        FileIO.writeText(FileIO.join(blocker, "x"), "") // a directory where the new content would go
        try {
            assertTrue(runCatching { store.save(LocalSettings(themeMode = "light")) }.isFailure)
            assertEquals("dark", store.load().themeMode)
        } finally {
            FileIO.delete(FileIO.join(blocker, "x"))
            FileIO.delete(blocker)
        }
        store.save(LocalSettings(themeMode = "light"))
        assertEquals("light", store.load().themeMode)
    }

    /** Before the first save there must be no file at all: its existence marks Setup as complete. */
    @Test
    fun aFailedFirstSaveLeavesNoSettingsFile() {
        val blocker = FileIO.join(dir, "local_settings.json.part")
        FileIO.writeText(FileIO.join(blocker, "x"), "")
        try {
            assertTrue(runCatching { store.save(LocalSettings()) }.isFailure)
            assertFalse(store.isSetupComplete())
        } finally {
            FileIO.delete(FileIO.join(blocker, "x"))
            FileIO.delete(blocker)
        }
    }

    @Test
    fun corruptFileFallsBackToDefaults() {
        FileIO.writeText(FileIO.join(dir, "local_settings.json"), "{ not valid json")
        assertEquals("system", store.load().themeMode)
    }

    @Test
    fun faviconMissedAtDefaultsToEmptyForAFileWrittenBeforeItExisted() {
        FileIO.writeText(FileIO.join(dir, "local_settings.json"), """{"themeMode":"dark"}""")
        val loaded = store.load()
        assertEquals("dark", loaded.themeMode)
        assertEquals(emptyMap(), loaded.faviconMissedAt)
    }

    @Test
    fun faviconMissedAtRoundTrips() {
        store.save(LocalSettings(faviconMissedAt = mapOf("f1" to 1_000L, "f2" to 2_000L)))
        assertEquals(mapOf("f1" to 1_000L, "f2" to 2_000L), store.load().faviconMissedAt)
    }

    @Test
    fun collapsedFolderIdsDefaultsToEmptySet() {
        assertEquals(emptySet(), store.load().collapsedFolderIds)
    }

    @Test
    fun collapsedFolderIdsRoundTrips() {
        store.save(LocalSettings(collapsedFolderIds = setOf("d1", "d2")))
        assertEquals(setOf("d1", "d2"), store.load().collapsedFolderIds)
    }

    @Test
    fun expandedTagIdsDefaultsToEmptySet() {
        assertEquals(emptySet(), store.load().expandedTagIds)
    }

    @Test
    fun expandedTagIdsRoundTrips() {
        store.save(LocalSettings(expandedTagIds = setOf("t1", "t2")))
        assertEquals(setOf("t1", "t2"), store.load().expandedTagIds)
    }

    @Test
    fun meteredSyncModeDefaultsToDeltasOnlyForANewInstall() {
        assertEquals(MeteredSyncMode.DELTAS_ONLY, store.load().effectiveMeteredSyncMode)
    }

    @Test
    fun meteredSyncModeRoundTripsWithTheLegacyKeyWritten() {
        for (mode in MeteredSyncMode.entries) {
            store.save(LocalSettings().withMeteredSyncMode(mode))
            val text = checkNotNull(FileIO.readText(FileIO.join(dir, "local_settings.json")))
            assertTrue(text.contains("\"meteredSyncMode\": \"${mode.id}\""), text)
            assertTrue(text.contains("\"syncOnMeteredNetwork\": ${mode == MeteredSyncMode.ALWAYS}"), text)
            assertEquals(mode, store.load().effectiveMeteredSyncMode)
        }
    }

    @Test
    fun aFileWrittenBeforeTheModeExistedMapsTheLegacySwitch() {
        val file = FileIO.join(dir, "local_settings.json")
        FileIO.writeText(file, """{"themeMode":"dark","syncOnMeteredNetwork":true}""")
        assertEquals(MeteredSyncMode.ALWAYS, store.load().effectiveMeteredSyncMode)

        FileIO.writeText(file, """{"themeMode":"dark","syncOnMeteredNetwork":false}""")
        assertEquals(MeteredSyncMode.NEVER, store.load().effectiveMeteredSyncMode)

        // An existing file that never had the switch: it was off, which meant no sync over mobile data.
        FileIO.writeText(file, """{"themeMode":"dark"}""")
        assertEquals(MeteredSyncMode.NEVER, store.load().effectiveMeteredSyncMode)
        assertEquals("dark", store.load().themeMode)
    }

    @Test
    fun anUnknownModeFallsBackToTheLegacyKeyAndKeepsEveryOtherSetting() {
        val file = FileIO.join(dir, "local_settings.json")
        FileIO.writeText(file, """{"themeMode":"dark","refreshIntervalMinutes":60,"meteredSyncMode":"some_future_mode","syncOnMeteredNetwork":true}""")
        val loaded = store.load()
        assertEquals("dark", loaded.themeMode)
        assertEquals(60, loaded.refreshIntervalMinutes)
        assertEquals(MeteredSyncMode.ALWAYS, loaded.effectiveMeteredSyncMode)

        FileIO.writeText(file, """{"themeMode":"dark","meteredSyncMode":"some_future_mode"}""")
        assertEquals(MeteredSyncMode.NEVER, store.load().effectiveMeteredSyncMode)
    }

    @Test
    fun aKnownModeWinsOverTheLegacyKey() {
        FileIO.writeText(FileIO.join(dir, "local_settings.json"), """{"meteredSyncMode":"never","syncOnMeteredNetwork":true}""")
        assertEquals(MeteredSyncMode.NEVER, store.load().effectiveMeteredSyncMode)
    }

    @Test
    fun loadingOldSettingsFileWithoutExpandedTagIdsKeyStillWorks() {
        // Simulates a `local_settings.json` written before `expandedTagIds` existed.
        FileIO.writeText(
            FileIO.join(dir, "local_settings.json"),
            """{"themeMode":"dark","collapsedFolderIds":["d1"]}""",
        )

        val s = store.load()

        assertEquals("dark", s.themeMode)
        assertEquals(setOf("d1"), s.collapsedFolderIds)
        assertEquals(emptySet(), s.expandedTagIds)
    }

    @Test
    fun lastFtsRebuiltAtRoundTrips() {
        assertEquals(null, store.load().lastFtsRebuiltAt)
        store.save(LocalSettings(lastFtsRebuiltAt = 1_700_000_000_000L))
        assertEquals(1_700_000_000_000L, store.load().lastFtsRebuiltAt)
    }

    @Test
    fun windowPlacementDefaultsToFloating() {
        assertEquals("floating", store.load().windowPlacement)
    }

    @Test
    fun windowPlacementRoundTrips() {
        store.save(LocalSettings(windowPlacement = "maximized"))
        assertEquals("maximized", store.load().windowPlacement)
    }

    @Test
    fun windowPositionDefaultsToNull() {
        val s = store.load()
        assertEquals(null, s.windowX)
        assertEquals(null, s.windowY)
    }

    @Test
    fun windowPositionRoundTrips() {
        store.save(LocalSettings(windowX = 100.0, windowY = 50.0))
        val s = store.load()
        assertEquals(100.0, s.windowX)
        assertEquals(50.0, s.windowY)
    }

    @Test
    fun loadingOldSettingsFileWithoutWindowPlacementKeyStillWorks() {
        // Simulates a `local_settings.json` written before `windowPlacement`/`windowX`/`windowY` existed.
        FileIO.writeText(
            FileIO.join(dir, "local_settings.json"),
            """{"themeMode":"dark","windowWidth":800.0,"windowHeight":600.0}""",
        )

        val s = store.load()

        assertEquals("dark", s.themeMode)
        assertEquals("floating", s.windowPlacement)
        assertEquals(null, s.windowX)
        assertEquals(null, s.windowY)
    }

    @Test
    fun loadingOldSettingsFileWithoutCollapsedFolderIdsKeyStillWorks() {
        // Simulates a `local_settings.json` written before `collapsedFolderIds` existed.
        FileIO.writeText(
            FileIO.join(dir, "local_settings.json"),
            """{"themeMode":"dark","fontSizeScale":1.0,"refreshIntervalMinutes":30,"startMinimized":false,"cloudStorageType":null,"notificationEnabled":true,"lastCacheCleanupAt":null,"windowWidth":null,"windowHeight":null,"feedListPaneWidth":260.0,"articleListPaneWidth":360.0}""",
        )

        val s = store.load()

        assertEquals("dark", s.themeMode)
        assertEquals(emptySet(), s.collapsedFolderIds)
    }
}
