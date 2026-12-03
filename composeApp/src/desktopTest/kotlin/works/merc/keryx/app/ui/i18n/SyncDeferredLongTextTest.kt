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
            "Not synced for over a day — automatic sync is on hold to save data. Connect to a network without data limits, check your data settings, or use Sync Now.",
            resolveNotificationText(NotificationText.SyncDeferredLong),
        )
    }

    @Test
    fun resolvesToTheJapaneseText() = runTest {
        Locale.setDefault(Locale.JAPANESE)
        assertEquals(
            "1 日以上同期していません。通信量を抑えるため、自動同期を保留しています。通信量の制限がない回線に接続するか、データ通信の設定を確認するか、「今すぐ同期」を実行してください。",
            resolveNotificationText(NotificationText.SyncDeferredLong),
        )
    }
}
