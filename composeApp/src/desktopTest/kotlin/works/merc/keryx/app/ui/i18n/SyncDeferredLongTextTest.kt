package works.merc.keryx.app.ui.i18n

import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.NotificationText
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [NotificationText.SyncDeferredLong] resolves to its English and Japanese wording. Lives in
 * desktopTest rather than next to [NotificationTextsTest] because switching the locale needs
 * `java.util.Locale` (see [JapanesePluralResolutionTest]).
 */
class SyncDeferredLongTextTest {

    private lateinit var originalLocale: Locale

    @BeforeTest
    fun setUp() {
        originalLocale = Locale.getDefault()
    }

    @AfterTest
    fun tearDown() {
        Locale.setDefault(originalLocale)
    }

    @Test
    fun resolvesToTheEnglishText() = runTest {
        Locale.setDefault(Locale.ENGLISH)
        assertEquals(
            "Sync has been on hold for over a day to save data. Connect to Wi-Fi, or use Sync Now.",
            resolveNotificationText(NotificationText.SyncDeferredLong),
        )
    }

    @Test
    fun resolvesToTheJapaneseText() = runTest {
        Locale.setDefault(Locale.JAPANESE)
        assertEquals(
            "通信量を抑えるため、1 日以上同期を保留しています。Wi-Fi などに接続するか、「今すぐ同期」で同期してください。",
            resolveNotificationText(NotificationText.SyncDeferredLong),
        )
    }
}
