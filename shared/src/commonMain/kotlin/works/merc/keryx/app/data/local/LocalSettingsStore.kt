package works.merc.keryx.app.data.local

import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import works.merc.keryx.app.core.LOCAL_SETTINGS_FILE_NAME
import works.merc.keryx.app.core.MeteredSyncMode
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.FileIO

/**
 * Reads/writes [LocalSettings] to `local_settings.json`. Setup completion is
 * defined as "the settings file exists".
 *
 * [dirOverride] lets tests point at a temp directory.
 */
open class LocalSettingsStore(
    private val dirOverride: String? = null,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    },
) {
    private val path: String
        get() = FileIO.join(dirOverride ?: AppDirs.appDataDir(), LOCAL_SETTINGS_FILE_NAME)

    open fun load(): LocalSettings {
        val text = FileIO.readText(path) ?: return LocalSettings()
        return runCatching { withMeteredSyncModeMigrated(json.decodeFromString<LocalSettings>(text), text) }
            .getOrDefault(LocalSettings())
    }

    /**
     * A file with no `meteredSyncMode` key — written before the three-way setting existed, or by an
     * older build that rewrote it without the key — takes its mode from the legacy switch
     * `syncOnMeteredNetwork` ([MeteredSyncMode.resolve]: on is [MeteredSyncMode.ALWAYS], off
     * [MeteredSyncMode.NEVER], which is what "off" meant), whereas a new install, with no file at all,
     * gets [MeteredSyncMode.DEFAULT]. The decoded object cannot tell an absent key from the default, so
     * the JSON is inspected — here, the one place that does. Trade-off: "Changes only" is stored with
     * the legacy switch off, so downgrading and upgrading again brings it back as "never"
     * (the safe side).
     */
    private fun withMeteredSyncModeMigrated(settings: LocalSettings, text: String): LocalSettings {
        if (METERED_SYNC_MODE_KEY in json.parseToJsonElement(text).jsonObject) return settings
        return settings.copy(meteredSyncMode = MeteredSyncMode.resolve(null, settings.syncOnMeteredNetwork).id)
    }

    /**
     * Replaces the file in one step, so a write that fails or is cut short partway leaves the previous
     * settings — or, before the first save, no file, whose existence would mark Setup as complete.
     */
    open fun save(settings: LocalSettings) {
        val partPath = "$path.part"
        FileIO.writeText(partPath, json.encodeToString(settings))
        SystemFileSystem.atomicMove(Path(partPath), Path(path))
    }

    fun isSetupComplete(): Boolean = FileIO.exists(path)

    private companion object {
        /** The JSON key of [LocalSettings.meteredSyncMode]. */
        const val METERED_SYNC_MODE_KEY = "meteredSyncMode"
    }
}
