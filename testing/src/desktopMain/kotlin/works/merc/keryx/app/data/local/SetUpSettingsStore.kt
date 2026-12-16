package works.merc.keryx.app.data.local

/**
 * A settings store over [dir] as it is once Setup is complete: the settings file exists (written with the
 * defaults unless a test already put one there), so a `SettingsRepository` over it persists changes.
 *
 * Saves take a lock: a test's repository writes inline (`Dispatchers.Unconfined`), so on whichever thread
 * made the change, while production serializes every write on one.
 */
class SetUpSettingsStore(dir: String) : LocalSettingsStore(dirOverride = dir) {
    init {
        if (!isSetupComplete()) save(LocalSettings())
    }

    @Synchronized
    override fun save(settings: LocalSettings) = super.save(settings)
}
