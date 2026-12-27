# バックグラウンド更新

[English](background-update.md)

## プラットフォーム方針

| プラットフォーム | 更新 | 実装 |
| --- | --- | --- |
| Windows / macOS / Linux | ✅ 指定間隔で確実に実行 | コルーチンによる周期ループ（現行） |
| Android | ✅ 概ね指定間隔（Doze / App Standby の影響を受ける） | `WorkManager` の `PeriodicWorkRequest`（現行） |
| iOS | ⚠️ OS が実行タイミングを判断 | `BGAppRefreshTask`（現行） |

## デスクトップ実装（`desktopMain/main.kt` + `StartupTasks.kt`）

`main()` でアプリスコープのコルーチンを起動し、`refreshIntervalMinutes` の間隔でループする。以下は
要約で、各周回のエラー処理と、独立した間隔で走るアップデート確認は省略している。`backgroundUpdateLoop`
自体はデスクトップ専用（単純なコルーチンループ。Android 側の対応物は `WorkManager` の
`PeriodicWorkRequest` — 上のプラットフォーム方針の表と後述の「Android 実装」を参照）だが、毎周回
実行する処理はプラットフォーム非依存の commonMain のコードなので、Android 側の worker は重複実装せず
同じ実装を呼んでいる: `domain/RefreshCycleRunner.kt` の `RefreshCycleRunner.run`（更新 → 新着記事通知 →
同期のサイクル。手動更新と引っ張って更新も、その `runIfIdle` 経由で同じものを通る。手動更新は、自動のサイクルが
すでに走っていれば何も始めずにそれに相乗りし、そのサイクルの結果（と新着記事通知）を `joinAutomaticCycle` 経由で報告する）と、
`domain/StartupMaintenanceTasks.kt` の `checkForUpdateAndNotify` / `maybeRebuildFtsIndex` である。

```kotlin
while (true) {
    val minutes = settings.refreshIntervalMinutes
    delay(if (minutes <= 0) 60_000L else minutes * 60_000L)  // 「手動」（minutes <= 0）は 1 分ごとに起床
    if (minutes > 0) {
        refreshCycleRunner.run()  // 更新サイクル1回: 全フィード更新（ETag / Last-Modified 差分取得）→
                                  // 新着があり通知が有効なら NewArticleNotifier.notifyIfEnabled(...)
                                  // → CloudSession.isConnected() ならクラウド同期
    }
    maybeRebuildFtsIndex()        // FTS 全再構築の日次 heal（後述）
}
```

- 設定間隔は毎ループ読み直すため、設定変更は次サイクルから反映される（明示的な再スケジュール不要）。
- 更新中のエラーはクラッシュさせず、通知センターに記録する（`FeedRepository.refreshFeed` 内で処理）。Android ではさらに Snackbar でも通知するが、アプリのウィンドウが実際にフォーカスを持っている間に限る。そのため `FeedRefreshWorker` がバックグラウンドで積んだものは保留され、ユーザーが戻ってきた時点で通知される（見られないままタイムアウトすることがない）。[error-design.ja.md](error-design.ja.md) の「通知センター」を参照。
- 新着通知は同じ `NewArticleNotifier.trayEvents` を入力として、`KeryxTray` 自身の振り分け順にしたがって
  プラットフォームごとに 4 経路で OS へ渡す（`TrayState` は Compose の `application {}` スコープ内でしか
  作れないため、`MutableSharedFlow` で橋渡しする）。macOS の `MacTray` と Windows の `WindowsTray` は
  どちらも `TrayIcon.displayMessage` を呼び、StatusNotifierItem ホストがある Linux は `LinuxTray` の
  `org.freedesktop.Notifications.Notify` を使う。残る唯一のケース——SNI ホストの無い Linux——だけが
  Compose 自体の `Tray()` コンポーザブルにフォールバックし、その `TrayState.sendNotification` を使う。
  詳細は [app-architecture.ja.md](app-architecture.ja.md) の「デスクトップトレイ」を参照。
- **自動の更新は、アプリが前面にある間は新着記事の通知を出さない。** 自動のサイクル（起動時の更新、
  このループ、Android の `FeedRefreshWorker`、iOS のバックグラウンド更新）はすべて、通知の前に
  `RefreshCycleRunner` で `domain/AppForeground` を確認し、「前面にある」間は通知を出さない——
  ユーザーは新着が届く様子を既に見ているため。手動の更新（すべて更新、引っ張って更新）は従来どおり
  通知する。各 UI は状態を報告するだけ: デスクトップはメインウィンドウがフォーカスを持つ間
  （`main.kt`、`LocalWindowInfo.isWindowFocused` から）、Android は `MainActivity` が resumed の間
  （`onResume`/`onPause`）、macOS はメインウィンドウがキーウィンドウの間（`AppDelegate`）、iOS は
  シーンフェーズが `active` の間（`KeryxApp`）。Apple アプリは `KeryxSdk.setAppForeground` を通して報告する。
  メインウィンドウの前に設定ウィンドウがあると、フォーカス（デスクトップ）やキーの状態（macOS）がそちらへ
  移るため、前面にないものとして扱う。UI の無いプロセス（`WorkManager` や `BGAppRefreshTask` による起動）は
  前面にない状態から始まる。[external-spec.ja.md](external-spec.ja.md) §9 の「更新のフィードバック」を参照。

## iOS 実装（`KeryxSdk.runBackgroundRefresh` + `appleApp/Keryx/Platform/BackgroundRefresh.swift`）

SwiftUI アプリの `backgroundUpdateLoop` はプロセスが動いている間しか走らないため、iOS では加えて
`BGAppRefreshTask`（`works.merc.keryx.refresh`。`project.yml` の `UIBackgroundModes: fetch` と
`BGTaskSchedulerPermittedIdentifiers`）をスケジュールする。`BackgroundRefresh.schedule` は
`refreshIntervalMinutes` を Android と同じ `backgroundRefreshSchedule`（15 分の下限。「手動のみ」は
リクエストの取り消し）に通し、リクエストの `earliestBeginDate` に設定する。リクエストは 1 回限りなので、
シーンがバックグラウンドへ移るとき、設定が変わったとき、そしてバックグラウンド実行の開始時に毎回
提出し直す。開始時の提出は SDK の開始を待つ前に行うので、長いマイグレーションの途中で実行枠が終わっても次の予定は残る。

SwiftUI の `.backgroundTask(.appRefresh(…))` ハンドラが `AppModel.runBackgroundRefresh` を呼び、それが
`KeryxSdk.runBackgroundRefresh` を呼ぶ。中身は `RefreshCycleRunner.runIfIdle` の 1 サイクル（更新、
同じ `OsNotificationPoster` 経由の新着記事 OS 通知、接続中なら同期）。他の自動のサイクルと同じく、
アプリが前面にある間は通知を出さない。iOS で前面にあるとはシーンフェーズが `active` の間のこと
（上の `AppForeground` を参照）で、バックグラウンド実行中は決してそうならない。セットアップ完了前は何もしない。起動時シーケンス、アップデート確認、
FTS の full rebuild は省く（バックグラウンドの実行枠は約 30 秒）。実行するのは
`ensureIndexedIfTableAbsent` だけで、`KeryxSdk.start` がテーブルを作っていれば何もしない。フォアグラウンドでサイクルが走っている間は `runIfIdle` により何もしない。
逆に、この自動のサイクルの実行中に引っ張るかすべて更新を実行すると、それに相乗りしてその結果を表示する
（`joinAutomaticCycle`）。枠の終了でタスクがキャンセルされると、共有している処理もキャンセルされる。

同じ理由で、`AppModel` は `startMaintenance()`（起動時シーケンスと更新ループ）を、SDK が開始した時点ではなく
シーンが最初にアクティブになったときに開始する（SDK はバックグラウンド起動でも開始するため。
メニューバーに常駐する macOS は SDK が開始した時点で始める）。更新ループが動くのはアプリが
フォアグラウンドにある間だけで、シーンがバックグラウンドに入ると `AppModel` が止め
（`KeryxSdk.stopRefreshLoop`）、次にアクティブになったときに新しい間隔で再開する。OS が停止中の
プロセスをバックグラウンド更新のために起こしている間にループのタイマーが満了しても、更新チェックや
FTS の再構築に枠を使わないようにするため。起動時シーケンスもその時点で実行中なら同様に止め、次にアクティブになったときに最初から再実行する。完了済みなら、そのプロセスでは再実行しない。

**従量制回線と低データモード。** バックグラウンド実行も、他の自動サイクルと同じ `RefreshCycleRunner` の
ゲートを通る（[sync-architecture.ja.md](sync-architecture.ja.md) の「ネットワークゲート」参照）: モバイル
回線やテザリングでは同期は「モバイルデータ通信での自動同期」の設定に従い（既定では差分だけをやり取りし、
大きな転送が必要になった時点で保留する）、低データモードでは同期を保留し、フィード更新もスキップする。iOS には Android の従量制でない回線を待つジョブに相当するものは
なく、アプリが中断中に保留された同期は、回線が許す次のバックグラウンド実行か前面での同期で行われる。

**アプリアイコンのバッジ。** アプリアイコンには未読の総数（`setBadgeCount`。macOS の Dock バッジと
同じ値）を、実行中とバックグラウンド実行のたびに更新して表示する。通知の許可が必要で、アプリは
「通知」設定がオンのときに許可を求める。

**制約。** タスクをいつ・どのくらいの頻度で実行するかは iOS が決める——設定は遅延の下限にすぎない。
アプリスイッチャーからアプリを強制終了すると、次に手動で起動するまでバックグラウンド実行は止まる。

## Android 実装（`androidMain/background/` + `AndroidStartupTasks.kt`）

`KeryxApplication.onCreate` から `startBackgroundRefresh`（`background/BackgroundRefresh.kt`）を
呼ぶ。これはプロセスが生きている間ずっと `SettingsRepository.localSettings` の
`refreshIntervalMinutes` を監視し、`WorkManager` の一意な周期ジョブ（`"feed_refresh"`）をその値に
同期し続ける — そのため設定変更は再起動なしに即座に反映される。設定値からスケジュールへの写像は
純粋関数 `domain/BackgroundRefreshSchedule.kt` の `backgroundRefreshSchedule`（commonMain に置き、
単体テスト済み — このモジュールには Android 固有クラスをテストする `androidUnitTest` ソースセットが
無いため）: 「手動」（`<= 0`）はジョブを完全にキャンセルし、`WorkManager` 自体の最短間隔
（`PeriodicWorkRequest.MIN_PERIODIC_INTERVAL_MILLIS`、15分）を下回る正の値はそれに切り上げる
（無効化はしない）。アプリの UI 自体は15分未満の値を提示しないため、これは手動編集や移行された
`local_settings.json` の場合にのみ関係する。

`background/FeedRefreshWorker.kt`（`CoroutineWorker`。`WorkManager` 自身の `WorkerFactory` が
リフレクションでインスタンス化するため、依存関係はコンストラクタ注入ではなく `doWork()` 内で
`KoinPlatform.getKoin()` から解決する）は、デスクトップの `backgroundUpdateLoop` が毎周回実行する
のとまったく同じ手順を実行する: `RefreshCycleRunner.run`（フィード更新とその新着記事通知 →
`CloudSession.isConnected()` が真なら `SyncRepository.sync(SyncTrigger.AUTOMATIC)`）→ `shouldCheckForUpdate` が true の場合のみ `checkForUpdateAndNotify` → `maybeRebuildFtsIndex`。
Android の `CloudSession` は Dropbox と OneDrive に加え、Play 開発者サービスが利用できる環境でのみ
Google Drive も持つ（[sync-architecture.ja.md](sync-architecture.ja.md) の
「Android での Google Drive」参照）ため、ユーザーがそのいずれとも連携していない場合、あるいは
連携済みでも `autoSyncSuspended` が真の間（直前の `CloudDataIncompatibleException` により、リセットまたは手動同期成功まで
`SyncTrigger.AUTOMATIC` の試行がゲートされる状態。`SyncRepository.sync` 自身の KDoc 参照）は
`sync()` が本当の no-op になる。捕捉した例外（`sync()` 自身の `Result` 型ではなく予期しない失敗）は
`Result.retry()` を返し、リトライは `WorkManager` 自身のバックオフ方針に委ねる。`sync()` が
`Result.Err` を返した場合は別途扱われ、`error-design.md` のオートリトライ表がリトライ可能と定める
分類（`CloudStorageException`）に限り `Result.retry()` とし、リトライ不可と定める恒久的な失敗
（`CloudAuthException`/`SchemaVersionException`/`CloudDataIncompatibleException`）は次回の
定期実行に委ねる。

**従量制回線とデータセーバー。** 周期ジョブの `NetworkType.CONNECTED` 制約は維持する: 従量制回線でも
フィード更新は実行し、同期ステップは「モバイルデータ通信での自動同期」の設定に従う（既定では差分だけを
やり取りし、大きな転送が必要になった時点で保留する）。データセーバーがオンのときは同期を保留し、サイクルの
フィード更新もスキップする —
[sync-architecture.ja.md](sync-architecture.ja.md) の「ネットワークゲート」参照。OS でアプリにデータ使用を
無制限に許可した場合はデータセーバーの対象外となり、そのように扱われる。

**保留された同期。** `KeryxApplication.onCreate` は `startDeferredSyncHandoff`
（`background/DeferredSync.kt`）も呼ぶ。これはプロセスが生きている間ずっと
`SyncRepository.syncDeferredForNetwork` を監視し、立つたびに `NetworkType.UNMETERED`（従量制回線でも自動同期に
全部を許す設定 —「常に同期」— の場合は `NetworkType.CONNECTED`。`NetworkUsagePolicy.deferredSyncNeedsUnmeteredNetwork`）を
条件とする一意な単発 `DeferredSyncWorker`（`"deferred_sync"`、`ExistingWorkPolicy.KEEP` なので連続して保留されても
ジョブは 1 つ）を enqueue する。確実に通せるのは従量制でない回線だけである:
「差分のみ同期」では大きな転送が必要な保留があり、データセーバーによる保留も従量制回線では保留される
（データセーバーをオフにすれば従量制回線でも通るが、ジョブは安全側で待つ）。実効値は
`LocalSettings.effectiveMeteredSyncMode` から読む。起動時と、この設定が変わるたびに — 保留中かどうかにも、
どのプロセスが enqueue したジョブかにも関係なく — 未完了ジョブの制約を `WorkManager.updateWork` で設定に揃える
（`NetworkUsagePolicy.deferredSyncJobNeedsUpdate`）。ジョブ・enqueue 時刻・試行回数は保たれ、実行中の試行は
中断されず、次の試行から新しい制約で待つ。
Worker は `SyncRepository.sync(SyncTrigger.AUTOMATIC)` を呼ぶだけで、
同期が許可される回線ではネットワークゲートを通過し（`autoSyncSuspended` の対象であることは変わらない）、
`FeedRefreshWorker` と同じく `CloudStorageException` のときにリトライし、同期の後でフラグが再び立っている
ときもリトライする（ゲート評価前に回線が制限付きに戻って同期が保留された場合や、同期が大きな転送の手前で
止まった場合で、この一意なジョブだけがそれを実行できるため。リトライでもジョブのネットワーク制約は維持される）。アプリを閉じた後で端末が
Wi-Fi につながったときに保留中の変更を同期するのはこのジョブ — `SyncRepository` 自身のプロセス内の待機
ジョブはプロセスが生きている間しか働かない。このプロセス内でフラグが下りたとき（プロセス内の待機ジョブが引き継いだ、同期が成功した、または
接続が解除された）はジョブを取り消す。以前のプロセスが残したジョブは、その変更がまだ同期されていない
ため、起動時に取り消すことはない。

`MainActivity.onCreate` から `runAndroidStartupTasks`（`AndroidStartupTasks.kt`）を呼ぶ —
デスクトップの `runStartupTasks` に相当するが、macOS 固有の translocation 警告（Android には該当
概念がない）を除く。5つのステップをそれぞれ独立して実行する（`runMaintenanceStep`）ため、1ステップが
例外を投げても（例: `maybeRebuildFtsIndex` が `FtsManager` の `busy_timeout` に達する場合）残りの
ステップをスキップさせない:

1. 初回クラウド同期——デスクトップの `runStartupTasks` と同じ位置・同じゲート。
2. フィード更新とその新着記事通知（1 と 2 は同期を先に行う1回の `RefreshCycleRunner.run` サイクル
   として実行される）
3. キャッシュ削除 `cleanUpArticleCacheAfterCycle`（後述）。
4. `checkForUpdateAndNotify`
5. `maybeRebuildFtsIndex`

（ステップ2・4・5は `FeedRefreshWorker` が実行するのと同じ3関数——後述——から、ステップ1で既にカバー済みの
同期処理を除いたもの。）

これは意図的に `Application.onCreate` ではなく **Activity** 側に置いている:
後者は `WorkManager` が `FeedRefreshWorker` を実行するためにプロセスを起こしたときにも走るため、
バックグラウンド起床のたびに起動時処理一式を実行すると、Worker 自身が直前に行った更新/同期/更新確認/
FTS 処理と重複してしまう。プロセス内ガード（`domain/MaintenanceGate`）により、画面回転など Activity だけが
再生成される設定変更で `onCreate` が再度走ってもプロセス内で1回に保たれる。

**ガードはすべてのステップを一通り試行し終えた後にのみセットされ、その前ではない。**
セットアップが未完了という理由で早期に return した呼び出しや、失敗した呼び出しは、`FeedRefreshWorker` 自身が
実行しない `cleanUpArticleCacheIfDue` をこのプロセスで実行する唯一の機会を消費しない。同じ理由で、
`FeedRefreshWorker` がメンテナンスロックを保持している間（データベースを開いている最中に始まった Worker など）は、
この処理は飛ばされずに待つ。逆に Worker は、この処理の実行中は飛ばされる。この処理はまずデータベースが開くのを待つ（`AppStartup`）ので、
その間に再生成された Activity の分がすべて同時に動き出す。そのためガードの確認はロックを取ったあとに行う。

新着記事の OS 通知は `domain/OsNotificationSink.kt`（`fun interface`、
`post(message: String, count: Int)`）経由で届く。Android は
`platformModule` でこれを `platform/AndroidNotificationSink.kt`（`NotificationManagerCompat` で
投稿する実装）に束縛しており、デスクトップの `NewArticleNotifier.trayEvents` を購読する経路とは
別系統になっている（理由はそのクラス自身の KDoc を参照: `WorkManager` に起こされたプロセスでは、
更新が終わった時点で `trayEvents` の購読者が既に張られている保証が無い — `trayEvents` は replay 0 で、
購読者がいない間に発行されたものは黙って捨てられるため。デスクトップ自身の束縛は同じ理由で no-op に
なっている）。自動の更新（起動時または `FeedRefreshWorker`）は、`MainActivity` が resumed の間は何も
投稿しない（`AppForeground`、上記参照）。Activity の無い、`WorkManager` に起こされたプロセスは前面にない
ものとして扱う。`AndroidNotificationSink` は投稿のたびに
`NotificationManagerCompat.areNotificationsEnabled()` でガードしており、これ1回で Android 13+ の
`POST_NOTIFICATIONS` ランタイム権限とユーザーによるアプリ/チャンネル単位のブロックの両方をカバーする。
権限自体は `platform/NotificationPermission.kt` の `rememberNotificationPermission`
（`isGranted`（再開時に読み直す）と各リクエストの結果を返す `NotificationPermissionController`）で
要求し、その流れは `ui/settings/NotificationPermissionFlow.kt` が決める。ユーザー自身の
「通知を有効にする」設定は権限に追従し、権限が拒否されたまま ON で残ることはない。設定が ON で
権限が未許可のまま Home を初めて表示したとき、`App.kt` はアプリ内の説明を1回だけ表示する。
［許可する］でシステムの要求へ進み、［今はしない］または拒否で設定を OFF にするので、説明が起動の
たびに出ることはない。`NotificationsTab` で設定を ON にした場合は文脈が明らかなので、説明なしで
システムの要求へ進み、拒否されればスイッチは OFF のまま。ユーザーがシステムダイアログを2回拒否
（「今後表示しない」）した後は、Android はそれ以降の要求をダイアログなしで即座に拒否するため、
拒否の後はタブのスイッチの下に、OS 側のアプリの通知設定（`Settings.ACTION_APP_NOTIFICATION_SETTINGS`）
を開く行を表示し、そこから許可できるようにしている。書き換えるのは端末ローカルの
`local_settings.json` の `notificationEnabled` だけで、同期対象は何も変わらない。

投稿する通知の小アイコンは `composeApp/src/androidMain/res/drawable/ic_stat_keryx.xml` —
`design/icons/svg/app_icon_foreground.svg` から手作業で変換した、Keryx ロゴマークのモノクロ・
アルファのみのシルエット VectorDrawable（VectorDrawable には `<rect>`/`<circle>` に相当する要素が
無いため変換が必要だった）で、`:composeApp` 自身の `androidMain/res/`（`works.merc.keryx.app.R` を
生成する通常の AGP リソースディレクトリで、Compose Multiplatform 自身の `composeResources/` とは
別物）に置かれている — `:composeApp` は `:androidApp` のリソースに依存できないため、
ランチャーアイコンと同じ `androidApp/src/main/res/` には置けない。`OsNotificationSink.post` に渡す
`count` パラメータは `NotificationCompat.Builder.setNumber` に転送しており、これが影響するのは
ランチャーアイコンの長押しメニューに出る件数だけで、**アイコン自体に描かれる数字ではない**。
アクティブな通知と独立してアプリアイコンのバッジ数を設定する API は Android に存在しない（iOS の
`setApplicationIconBadgeNumber` に相当するものが無い）ため、デスクトップの `IconBadge.kt`
（`drawUnreadBadge` — 総未読数を Dock/タスクバー/ウィンドウアイコンに直接合成する）とは異なり、
Android は完全に OS 自身の通知ドット（未読数ではなく、通知が現在アクティブかどうかに連動）と、
上記の長押し件数だけに頼っている。これは埋めるべきギャップではなく意図的な非対称である —
アイコンレベルのバッジを維持するためだけに、消せない通知を出し続けることは Android 自身の通知
モデルに反する。ユーザー向けの要約は `external-spec.ja.md` §7 を参照。

アプリ内の「アップデートを確認」（`checkForUpdateAndNotify` と設定の「アップデート」タブ）は
`platform/SelfUpdateCheck.kt` の `selfUpdateCheckSupported` でゲートしている。これは
`core/UpdateDistribution.kt` の `isSelfUpdateCheckSupported` に自アプリのインストール元パッケージ名を
渡した結果と、ビルド自身が許可しているかどうかを使う（`com.android.vending` / 旧
`com.google.android.feedback`、および F-Droid クライアント —— `org.fdroid.fdroid`、`org.fdroid.basic`、
`org.fdroid.fdroid.privileged`、Droid-ify、Neo Store → 無効、それ以外（`null` を含む）→ 有効。デスクトップの
「常に有効」と同じ既定値）。後者については、`fdroid` flavor のマニフェストが
`works.merc.keryx.SELF_UPDATE_CHECK` meta-data を `false` にしており
（`SelfUpdateCheck.android.kt` の `distributionAllowsSelfUpdate`）、その APK をどのインストーラーが
届けたかに関係なく確認がオフになる —— そのビルドは F-Droid クライアントが更新するうえ、GitHub の
アップデートで置き換えると、Google Drive と更新確認を持つ `github` flavor に変わってしまうからである。これは Google Play のポリシー要件
ではなく UX 上の判断である — Play が禁じているのはアプリが Play 以外の方法で**自身を置換すること**と
Play 以外からの実行可能コードのダウンロードであり、この機能はどちらも行っていない。理由は、Play（や F-Droid クライアント）は
既にアプリを更新しているため、そこに GitHub 版の更新導線をもう一つ並べるとユーザーがどちらを
使えばよいのか混乱するからである。

## アプリ内アップデート

`selfUpdateCheckSupported` が確認そのものを提供している場所では、`domain/UpdateRepository`
（Koin の `single` なので、これ自身も進行中のダウンロードも設定ダイアログを閉じても生き続ける）が
「リンクを出すだけ」からさらに進めて、実際のダウンロードとインストールまでを、1 本の
`StateFlow<UpdateState>` の背後で駆動する: `Idle → Checking → (UpToDate | Available) →
Downloading → Verifying → Ready → Installing`、そして `Checking`/`Downloading`/`Verifying`/
`Installing` から `Failed` へも遷移しうる（`retryFailed` は `Installing` 段階での失敗を
`retryInstall` に分岐させる。これは `UpdateStage` の4つの値 `CHECK`、`DOWNLOAD`、`VERIFY`、
`INSTALL` と対応する——`Failed` に一切到達しない Android のインストール失敗ケースについては
後述）。アップデートの状態を表示する面——Updates 設定タブと、デスクトップトレイとアプリメニューの
Help メニューが共有する唯一のアップデートメニュー項目（どちらも `tray/UpdateMenuEntry.kt` の
`updateMenuEntry` が解決する）——はすべて同じこの状態を読むので、いま何が起きているかについて
食い違うことはありえない。通知センターはそこに含まれない。通知センターに届くのは `UpdateRepository`
がいくつかの時点で投稿する通知だけなので（後述）、ダウンロードの失敗のような状態の変化がそこに
現れるとは限らない。**どの段階も無人では進まない**: 確認が自動的にダウンロードを始めること
はなく、ダウンロード済みファイルが自動的にインストールされることもない——ダウンロードもインス
トールも、それぞれ個別の明示的なクリックである（Updates タブのボタン、あるいはそのメニュー
項目）。

これは Compose アプリの更新機構である。macOS のリリースは SwiftUI アプリで、こちらは代わりに Sparkle で更新する。Mac App Store ビルドは App Store が更新する
（[app-architecture.ja.md](app-architecture.ja.md) の「配布と共存」参照）。そのため macOS では、以下の `.app` の
経路——`ditto` での展開、`codesign` と `Info.plist` の検査、App Translocation——が関わるのは、インストール済みの
Compose 版から SwiftUI アプリへの一度きりの移行（SwiftUI アプリの `.zip` は同じ検査を通る）と、内部用のビルドだけである。

- **どのファイルを、どうするか。** `UpdateChecker` が GitHub リリースの `assets[]` をパースし、
  `domain/UpdateAsset.kt` の `selectUpdateAsset` がこのビルドのインストール形態に合致するものを
  1 つ選ぶ（GitHub がまだ処理を終えていないアセットや、検証可能な `sha256` digest を持たない
  アセットは絶対に選ばない——詳細は下記「完全性検証」）——`.aab` はどの `UpdateAssetKind` の
  サフィックスにも一致しないため、そもそも候補になることがない。Linux は2つ以上のアーキテクチャで
  配布される唯一のプラットフォームなので、そのアセットサフィックスだけはアーキテクチャ別に選ばれる
  （`platform/PlatformOs.kt` の `hostArchitecture`。デスクトップでは `os.arch` から求める——
  `-linux-x86_64.zip` / `-linux-arm64.zip`）。このプロジェクトが対応するアセットを持たない
  アーキテクチャ（`HostArchitecture.UNKNOWN`）では、`selectUpdateAsset` は実際にそのアセットが
  存在しない場合と同じく「見つからない」を返す——一番近いものを推測することはない。macOS
  （arm64 専用）と Windows（x86_64 専用）のアセット名は `hostArchitecture` に関わらず固定のまま。
  `selectUpdateAsset` にはさらに2つのガードがある——正当な GitHub リリースが返すことはあり得ないが、
  破損または悪意あるレスポンスへの耐性として存在するものだ: `assetNamePattern` は**完全一致**
  （`^Keryx-[A-Za-z0-9._+-]+<suffix>$`）を要求し、`/` や `\` を含む名前を無害化するのではなく
  拒否する——これは `UpdateAsset.name` が `<cacheDir>/updates/<version>/` 配下のパス要素になるため、
  チェックしない名前はパストラバーサルの経路になり得るという意味で本質的な安全策である。また
  `sizeBytes` は `1..MAX_PLAUSIBLE_UPDATE_ASSET_SIZE_BYTES`（1 GiB）の範囲でなければならず、
  ありえない大きさの報告値による、上記の空き容量計算のオーバーフローを防ぐ。
  続いて `domain/UpdateInstallPolicy.kt`
  の `updatePlan` が、そのアセットに対して実際に何をすべきかを、インストール場所
  （`platform/InstallLocation.kt` の `detectInstallLocation()`——macOS の `.app`、Windows/Linux の
  portable ZIP、Windows の MSI インストール、Android のサイドロード、……）と、すでに選択済みの
  アセット（無ければその不在）だけから、ネットワークにもファイルシステムにも一切触れず純粋に決める:
  `SelfReplace`（その場でファイルを置き換えて再起動）、`RunInstaller`（OS 自身のインストーラーへ
  引き渡す）、`OpenReleasePage`（この形態はその場で更新できない——Linux の deb/rpm インストール、
  Linux の Snap インストール（`InstallKind.LINUX_SNAP`。snapd が設定する環境変数 `SNAP` で検出する
  ——`/snap/keryx/<revision>/` マウントは読み取り専用のため、配布経路によらず自己置換は不可能）、
  macOS App Translocation、書き込めないインストール先、このリリースに合致するアセットが無い、
  など）、`NotOffered`（開発実行、または Google Play 経由でインストールされた Android ビルド）。
  `di/AppModule.kt` は `InstallLocation` をちょうど 1 回だけ、`UpdateChecker`/`UpdateRepository`/
  デスクトップの `UpdateInstaller` が共有する Koin `single` として解決する——それぞれが自前の
  コンストラクタ既定値 `detectInstallLocation()` を呼ぶに任せない。`parentWritable` は実際に
  ファイルシステムを探る（一時ファイルを作って消す）ため、3 つの独立したライブプローブが互いに
  食い違いうるし、起動経路で 3 回繰り返すこと自体も無駄になる。この帰結として——プロセス起動時に
  このプローブが読んだ値（とりわけ `translocated`/`parentWritable`）は、そのプロセスの寿命いっぱい
  凍結される。変わるのは再起動をまたいだときだけで、セッション中に変わることはない。この決定の中で
  実行中のプロセス内で正当に変わりうるのは `check()` が見るアセットだけであり、これはまさに
  下記のリリース監視の仕組みが前提にしていることでもある。`UpdateInstaller.canInstall(plan)` は
  これとは別の、より狭い問いにプラットフォームの `actual` が
  実行時に答えるもの——「何をすべきか」ではなく「この実行環境に今それが許されているか」
  （典型的には Android の「提供元不明のアプリ」同意）——であり、ダウンロードを始めるかどうかを
  ゲートする。`check()` は更新が見つかるたびにこれを一度解決し、`AvailableUpdate.installable` に
  畳み込む——Updates タブとトレイはどちらも `plan` 自身の `isInstallable` ではなくこちらを読む。
  `plan` は `SelfReplace`/`RunInstaller` を指していてもプラットフォームが拒否している場合があり、
  両サーフェスとも「ダウンロード」を押して実際に何か起きるかについて `startDownload()` 自身の
  ゲートと食い違ってはならないため。
- **まだアセットが無いリリースは `OpenReleasePage` ではなく「ここではまだリリースされていない」
  として扱う。** リリースワークフロー（`.github/workflows/release.yml`）は `release: published`
  で起動し、各プラットフォームのパッケージはそのあとで添付される: GitHub のリリースは
  `assets[]` が空のまま一瞬公開され（その長さを確かめ直すには、GitHub Releases API で最近の
  リリースの `published_at` とそのアセットの `created_at` を比べる）、その後すべてのパッケージが
  揃う。`UpdateChecker` 自身はこれを特別扱いしない——`selectUpdateAsset` が見つけた結果
  （その窓の間は `null`）をそのまま報告するだけ——なので、`domain/UpdateInstallPolicy.kt` の
  `awaitsReleaseAsset(location, asset)` が「ここでこのインストール形態が `OpenReleasePage` に
  落ちる理由が、アセットが無いことだけなのか」を問う唯一の場所になる（`updatePlan` 自身の
  `when (location.kind)` を鏡写しにしているので、`InstallKind` が増えたときは両方が答えを
  持たねばならない）。自己置換／インストーラー駆動の形態で、他に問題が何もない場合
  （translocated でない、書き込み可能、……）にのみ真になる。恒久的な理由でアセットが無い場合
  （Linux の deb/rpm、Linux の Snap、アセットはあるがプラットフォームが拒否している——Android の
  「提供元不明のアプリ」同意など）は偽のままで、即座に通知する。

  `domain/UpdateState.kt` の `nextStateAfterCheck` は、真と判定された場合を `UpdateStatus.UpToDate`
  と同じ分岐に畳み込む——`Available(installable = false)` は一切作られないので、`check()` 自身の
  通知ブロック（`after is UpdateState.Available` でゲートされている）は発火せず、トレイと Updates
  タブは「手動更新が必要」ではなく「最新」として読む。続いて `UpdateRepository` は
  **リリース監視**を開始（または継続）する: `runCheck(quiet = true)` が
  `UPDATE_RELEASE_WATCH_INTERVAL_MS`（30 秒——実測の空白は数分なので、アセットが揃ってすぐ
  これで捕まえられる）ごとに、`UPDATE_RELEASE_WATCH_MAX_ATTEMPTS`（360 回、約 3 時間）まで
  再チェックする。カウンタはバージョンごとではなく単一の値で追跡する——監視の途中でリリースが
  手動で取り消されて作り直される（タグを消して push し直す）こともあるため、`UpdateStatus.UpToDate`
  （取り下げ）と `UpdateStatus.Failed`（一時的なネットワーク障害）はどちらも進行中の監視を
  **継続**させ、終わらせない。監視が終わるのはアセットが実際に現れたとき、または予算を使い切った
  ときだけ（`recordWatchOutcome`——終わるときは理由を問わずカウンタを必ずリセットするので、通常
  スケジュールに戻った後の無関係な `UpToDate` を「まだ監視中」と誤読することはない）。`quiet` が
  これを見えないものにしている要——30 秒ごとに `UpdateState.Checking` が点滅することはなく、
  quiet な再チェック自身の一時的な失敗が `UpdateState.Failed` として表面化することもない。どちらも
  ユーザーが実際に依頼したチェックのためのものである。予算を設けているのは、一部の組み合わせでは
  絶対に解決しないため——例えばプレリリースタグに対する MSI インストール版は、`release.yml` が
  プレリリースでは `packageMsi` を丸ごとスキップするので該当する。その環境は通常の
  `updateCheckIntervalHours` スケジュールへフォールバックする（その環境の視点からは知らせるべき
  インストール可能なものが何も無いままなので、通知はどちらにせよ出ない）。

  `UpdateRepository` 自身の `checkMutex` が `runCheck` へのすべての呼び出しを直列化している——
  quiet なポーリングとユーザーが依頼した `check()` のネットワーク呼び出しが同時に進行することは
  なく、先に始まったチェックが（その時点で古くなった）結果を後から始まったチェックより後に
  適用してしまうことはない。

  `nextStateAfterCheck` はまた、`Ready` なダウンロードを「すでに手元にある同じもの」として
  扱い続ける条件に、バージョンだけでなくアセットの digest 一致も要求するようになった——さもないと、
  同じタグの下でリリースが作り直された場合（手作業でのアップロードやり直しなど）、古い、
  検証済みのファイルをインストーラーに渡してしまい、作り直された方を取りに行かなくなる。
- **ダウンロード。** 1バイトも取得する前に、`hasEnoughFreeSpaceForUpdate`（`UpdateRepository.kt`）が
  キャッシュディレクトリの空き容量を、アセットサイズに `REQUIRED_FREE_SPACE_MULTIPLE`（余裕を見て 3）を
  掛けた値と比較する。これを満たさなければ、ネットワークリクエストを一切行わずに
  `Failed(UpdateException(UpdateStage.DOWNLOAD, "Not enough free disk space"))` へ直行する。
  `data/remote/UpdateDownloader` は手動でリダイレクトを追う（共有 HTTP
  クライアントにはリダイレクトプラグイン自体が入っていない）。小さなホスト allowlist——
  完全一致の `github.com` と `api.github.com`（Releases API 自身が応答するホスト）、および
  先頭ドット必須のサフィックス一致 `.githubusercontent.com`（署名付きアセットのリダイレクト先。
  実例: `release-assets.githubusercontent.com`。先頭ドットにより `evilgithubusercontent.com` は
  決して一致しない）——を毎ホップ再検証し、`https` 以外は不可、`MAX_REDIRECTS` で頭打ちにする。
  ファイルは `<cacheDir>/updates/<version>/` 配下の `.part` パスへストリーミングされ、実サイズと
  SHA-256 の両方がリリース自身の値と一致して初めて最終的な名前へ原子的にリネームされる——
  「最終名が存在する＝検証済み」がパイプライン全体の不変条件になっている。1 リクエストごとの
  タイムアウト上書きが、共有クライアントの（もっと短い）通常のリクエストタイムアウトを置き換える
  — アップデートアセットは 100MB 超になりうるため。リクエストは素の `client.get()` ではなく必ず
  `prepareGet(…).execute { … }` を通す。これは書き方の好みではなく必須で、Ktor は既定で
  `SaveBody` プラグインを入れており、素の `get()` が返る前に**本文全体をメモリに読み切って
  しまう**——そのため転送が終わるまで進捗を報告できず、100MB 超が RAM に載ることになる。Ktor 3.5 の `skipSavingBody()` は
  deprecated な no-op なので、streaming 構文以外に回避手段は無い。進捗は整数パーセントが
  変わるたびにのみ発火するよう間引かれる（`shouldEmitProgress`——固定バイト幅ではなくパーセント
  自体をゲートにしているのは、どの消費側もそれより細かい解像度は表示できず、かつアセットサイズに
  よらず正しくスケールするため——これとは別に、より粗い 5% 刻みへの丸めがトレイメニューのラベル側で
  下流に発生する。下記「表示」参照）、キャンセルは `Failed` ではなく `Available` に戻す——ユーザー起因の
  中断は失敗ではない。中断からの再開は無い: リダイレクト先は約 1 時間で失効する署名付き URL の
  ため、失敗／キャンセルしたダウンロードは再開せず単にやり直す。`check()` は
  `<cacheDir>/updates/` も掃除し、現在の状態が参照しているバージョン以外（進行中の `.part` と
  `Ready` ファイルは保護する）をすべて削除するので、このリポジトリが参照しなくなったバージョンが
  ディスク上に無限に溜まることはない。
- **インストール。** 2 つのプラットフォーム別 `UpdateInstaller` は手法を共有していない:
  - **デスクトップ**（`platform/update/DesktopUpdateInstaller.kt`）:
    - **展開・検証・ステージング・引き渡し。** `platform/update/ArchiveExtractor.kt` 経由で自己置換用の
      ZIP をステージングディレクトリへ展開し（zip slip の拒否、エントリ数とバイト数の上限。シームに
      なっている理由は下記「展開がシームになっている理由」参照）、ヘルスチェックをかけ（実行ファイルが
      存在すること、macOS では `Info.plist` のバージョンとバンドル自身のコード署名も一致すること
      ——`codesign --verify --strict --deep`）、展開結果を現在のインストール先と同じボリュームへ
      移動し（スワップが単なる rename になるように）、detached ヘルパースクリプト
      （`platform/update/UpdateScriptWriter.kt`）を `ProcessLauncher` 経由で起動する。アプリが
      終了するのは、この引き渡しが実際に完了してから——インストーラーが `Launched` を返し、それを
      受けて `UpdateRepository` が `installLaunched` シグナルを流し、`main.kt` がそれを受け取った
      時点のみ。
    - **`Installing` を理由に終了しない理由。** この state はインストール開始の瞬間、まだ展開の最中に
      立つので、これで終了するとスクリプトが書き出される前にプロセスが死ぬ。
    - **スクリプトの形。** OS を問わずスクリプトの形は同じ: このプロセスの PID が終了するのを待ち、
      実行中のインストールを**退避**させ（`mv`。決して先に削除しない）、新しい方を**配置**し、
      それを**検証**し、途中で失敗すれば退避したコピーへ**ロールバック**する——これによりスワップ
      途中のクラッシュがインストール先を空にしてしまうことは無い。
    - **後始末。** この退避が常に素の `mv` であって削除してから移動するのではない以上、
      `DesktopUpdateInstaller` は新しい試行をステージングする直前に `.new` ステージング先と `.old`
      退避先の両方をあらかじめ消す（前回の試行がスクリプト実行前に失敗して残した `.old` が残っている
      と、この `mv` は上書きではなく入れ子になってしまう）。`extracted/` ステージングディレクトリを
      最初に消すのは別の理由による: *展開中に* kill された試行は部分ツリーを残し、どちらの展開器も
      既存の展開先を置き換えずマージするので、これを消さないと再試行したインストールが2つの
      バージョンを1つのバンドルに混ぜてしまう。さらに `cleanUpStaleSelfReplaceArtifacts` が残る
      2つを毎回の起動時に掃除する——これは無条件に安全: この行に到達している時点で、現在の
      `appRoot` はこのプロセス自身が動いている生きたインストールであり、スワップ途中のスクリプトが
      そのような状態を残すことは無いため。
    - **プラットフォーム別の振り分け。** Windows の MSI インストール済みビルドの場合は、代わりに
      PID の終了を待ってから `msiexec /i ... /passive /norestart` を実行するスクリプトを起動する
      （WiX の固定 `upgradeUuid` により、これは新規インストールではなく MajorUpgrade になる）。
      どちらの結果になっても exe パスに最終的に存在する方を再起動する——UAC を拒否した場合や
      アップグレードが失敗した場合でも、何も動いていない状態にはせず、元の動作していたインストール
      を再起動する。Linux の deb/rpm インストールは自己置換の対象に一切ならない（上記の
      `updatePlan` が既に `OpenReleasePage` へ振り分けている）——GUI から `pkexec`/`sudo` を呼び、
      失敗時の回復手段も無いという構成はリスクに見合わないと判断した。Linux の Snap インストールも
      同じ扱いになるが、理由はより単純で、`/snap/keryx/…` マウントが読み取り専用の squashfs
      イメージだからである——アプリ内アップデートが書き込みたくても書き込む先が無い。`release.yml`
      の `package-snap` ジョブは `SNAPCRAFT_STORE_CREDENTIALS` が設定されていれば Snap Store への
      公開を行う（`build.md` 参照）。Store からインストールされた snap は、このアプリ自身の
      アップデート経路とは無関係に、snapd 自身のバックグラウンド自動リフレッシュの恩恵を受ける。
      それでも `LINUX_SNAP` インストールはストアでの公開状況に関わらずすべて変わらず
      `OpenReleasePage` に振り分けられる——GitHub Release の添付ファイル（Store 公開物と同一の
      `.snap`）を `--dangerous` でサイドロードした場合は自動リフレッシュされず、`InstallLocation`
      は実行時にこの二つを区別する手段を持たないためである。
    - **展開がシームになっている理由。** **署名済みの** macOS バンドルはそもそもインプロセスで展開
      できないから: `CodeResources` は同梱 JDK の legal ディレクトリにある43個のシンボリックリンク
      を*リンクとして*封印しており、`java.util.zip` には格納されたリンクと通常ファイルを見分ける
      手段が無い——リンク先を中身に持つ通常ファイルとして書き出してしまい、上記の `codesign` チェック
      が毎回必ず落ちる。そのため macOS は `ditto -x -k`（`DittoArchiveExtractor`）で展開し、その前に
      `ZipExtractor.validate` を通す。`ditto` 自身は上限を持たないので、zip slip・エントリ数・
      展開後サイズのガードをこれで維持する。そしてこれが働く唯一の上限である: `ditto` に対する制約
      は300秒の上限だけで、それを超えると子プロセスを強制終了し、インストールはハングせず終了
      ステータスを理由に含めて失敗する。`validate` はサイズ上限を全エントリの解凍・破棄によって
      確定するので、macOS のインストールは書庫を2回解凍する（190MB級のバンドルで+1〜2秒程度、
      しかもユーザーが自分で開始した経路）。これは意図的である: ローカルヘッダの申告サイズは欠落
      し得るため、セントラルディレクトリから読むのは、細工された書庫に耐えることが目的の上限に
      ついて書庫自身のメタデータを信用することになる。また `ditto` と並走させると、拒否された書庫
      がディスクに何も残さないという性質を手放すことになる。
    - **`ditto` 実行後もまだ確認が必要なもの。** `validate` で確認できないのは格納されたリンクの
      *リンク先*（同じ `java.util.zip` の限界）なので、展開後に `DittoArchiveExtractor.verifyExtractedTree`
      がツリーを走査し、**ファイルシステム経由で**解決して展開先の外に出る symlink を拒否する。
      字句的な解決では不十分で、別の symlink に続く `..` はリンク先ではなくリンク自身に対して
      畳まれてしまう。`ditto` はこのガードではない（リンクを*たどらない*だけで、外を指すリンクを
      *作らない*わけではなく、作ったうえで exit 0 になる）。`ditto` が担うのは `..` を含むエントリ
      *名*を展開先へ正規化することで、これは展開先の*外*に書かれたものに対する唯一の防御である
      （展開先から始まる走査では見えないため）。`codesign` チェックは*脱出*に対する防御線としては
      まったく数えていない — バンドルディレクトリのみを検査するので、バンドルの隣に書かれた
      エントリは一度も見られない（[SECURITY.ja.md](../SECURITY.ja.md) 参照）。これらはすべて、
      書庫が既に通過している SHA-256 digest 照合の上に積み重なる。
    - **Windows / Linux。** アプリイメージに署名が無く、リンクが潰れても無効化されるものが無いため、
      インプロセスの経路（`InProcessArchiveExtractor` → `platform/ZipExtractor.kt`。呼び出し側が
      指定したエントリだけ実行ビットを復元する）のままにしている。それらの `legal/` のリンクは
      アプリ内アップデート後に相対パスを中身に持つファイルへ潰れるが、これは見落としではなく
      受容している: license テキストであり、アプリが実行するパスには決してないためである。
      ステージングの移動にも同じ要件と同じ罠がある: `FileSystemExtras` のボリューム跨ぎフォール
      バックは `NOFOLLOW_LINKS` 付きでコピーする。`Files.copy` も `Files.isDirectory` も既定で
      リンクをたどるため、そうしないとキャッシュとインストール先が別ボリュームにあるインストールで
      リンクがそのまま潰れてしまう。
  - **Android**（`platform/update/AndroidUpdateInstaller.kt`）はダウンロードした APK を
    `PackageInstaller` セッションへストリーム書き込みしてコミットする。以降は OS が引き継ぐ（自前の
    インストール確認を表示し、成功時にはこのプロセス自身を kill してくれるので、こちら側で何かする
    必要は無い）。Install をクリックした時点で `canRequestPackageInstalls()` が false の場合
    （宣言はされているがまだ許可されていない、あるいはダウンロード開始後に取り消された場合）、
    アプリは即座に失敗させる代わりに「提供元不明のアプリ」システム設定画面を開き、state を
    `Ready` のままにしておく——同意が得られた後の再クリックで再試行できるようにするため。
    `REQUEST_INSTALL_PACKAGES` は `github` distribution flavor のマニフェストにのみ宣言されており
    （`fdroid` flavor も宣言せず、確認自体をオフにしている）
    （`androidApp/build.gradle.kts` の `flavorDimensions` — `build.ja.md` 参照）、Google Play へ
    提出する方には含めない——Play のポリシーがこの権限を「他アプリのインストールを主目的とする
    アプリ」に限定していることと、Play が既にアプリ自身を更新してくれることの両方が理由。これを
    駆動するゲートである `canInstallAndroidApkUpdate`（`domain/UpdateInstallPolicy.kt`）は、どの
    flavor でビルドされたかで分岐するのではなく、**マージ済みマニフェスト**の権限を
    `canRequestPackageInstalls()` 経由で読む——`play` flavor の APK が Play を経由せずサイドロード
    される経路（Play Console のテスト配布、`bundletool`、社内配布）が実在し、そこでも正しく拒否
    しなければならないため。セッションをコミットした後の終端的な失敗（特に
    `STATUS_FAILURE_INCOMPATIBLE` ——このインストールと上書き対象の署名鍵の不一致。`build.ja.md`
    の Play App Signing の項を参照）はログには残すが `UpdateRepository.state` へは反映しない——
    コミット時点で既に同期的に `Installing` へ遷移済みであり、後から届く非同期の結果を反映する
    経路が無いため。成功時には OS がプロセスを先に kill するのでこの分岐に到達すること自体が無く、
    この既知の狭い UX 上のギャップは、到達しえないケースのためにレイヤーをまたぐコールバックを
    増やすよりも許容する、という判断である。
- **提示のしかた。** 準備ができてからではなく、`check()` が何かを見つけた時点から提示する:
  唯一のアップデートメニュー項目——デスクトップトレイとアプリメニューバーの Help メニューに
  同一のものが出る。どちらも `tray/UpdateMenuEntry.kt` の `updateMenuEntry` が組み立てる——は、
  `state` が動くのに合わせて
  「アップデート %1$s をダウンロード」「ダウンロード中… N%」（上記「ダウンロード」で述べた同じ進捗を、
  ここではさらに粗く 5% 刻みへ丸めたもの——Linux SNI の D-Bus メニューをレイアウト変更シグナルで
  溢れさせないために必要）、「検証中…」、
  「再起動して %1$s にアップデート」、「アップデートに失敗しました」と切り替わる（`%1$s` は対象
  バージョン——`strings.xml` の `tray_update_download`／`tray_update_restart` 参照）。
  この項目は状態によらず**常に存在する**: `Idle`／`UpToDate` では「更新をチェック」／
  「最新版です」となり、ユーザーが任意のタイミングで確認を要求する手段になる。インストール不可なものが
  見つかった場合は「新しいバージョンがあります」となる。すでに動作が
  進行中の状態（`Checking`／`Downloading`／`Verifying`／`Installing`）では、項目を消すのではなく
  無効化して表示するので、メニューの形がユーザーの目の前で変わることはない。
  初回セットアップの表示中は、トレイでも Help メニューでも、この項目はどの状態でも無効になる
  （ラベルはそのまま）。項目の動作はすべて設定ダイアログの Updates タブで行われ、設定はセットアップの
  上には決して開かないため——設定…項目自身と同じ条件である（`updateMenuEntry` の
  `settingsReachable`。設定を開く経路はすべて `ui/navigation/SettingsOpenRequests.kt` を通る）。
  **項目をクリックすると、表示内容に関わらず常に Updates タブが開き**、そこで確認または主操作を実行して
  結果をタブ内に表示する——タブ自身のボタンと同じ場所・同じフィードバックであり、最新版・失敗・
  インストール不可のいずれの結果も、タブの「アップデートを確認」を押した後と全く同じに見える（メニュー
  項目にはラベル以外何も出さない）。`Idle`／`UpToDate` とインストール不可の `Available` は確認を実行する
  （`SettingsViewModel.checkForUpdate` 経由。タブのボタンや開いた時の自動確認と同じ、実行中ガード付きの
  呼び出しなので、両者の間で 2 本目の確認が始まることはない）。インストール可能な `Available`、`Failed`
  （段階ごとの再試行）、`Ready` は `UpdateRepository.performPrimaryAction` を実行する——`UpdateMenuActions.kt` の
  `onUpdateMenuItemClicked` と `tray/TrayActionPolicy.kt` の `updateMenuAction` を参照。ウィンドウが
  隠れている状態からのクリックでは、先にウィンドウを前面に出す。
  Updates タブ自身の見出し行も同じ
  規則に従う——そのプランでは無効化されたボタンではなく、「ダウンロード」ボタンそのものが
  一切描画されない（`ui-guidelines` の「非表示より無効化を優先する」の例外に当たる: アプリ内
  インストーラが決して扱えないインストール形態は、*一時的に*無効というだけの話ではないため）。
  代わりに、理由を説明する `settings_update_manual_only` の注記文と、手動での代替手段として
  リリースページへのリンク（`LinkRow`。インストール可否に関わらず、リリース情報が判明していれば
  常に表示される）が置かれる。タブ自身の「アップデートを確認」ボタンは全く別の要素で、タブ下部の確認間隔
  コントロールの下に、`plan` に関わらず常に存在する——見出し行のボタンが「縮退した」先ではない。
  通知センターは、意味のある瞬間ごとに 1 行
  出す——`check()` が見つけた時点で「新しいバージョンがあります」、ダウンロードが終わった時点で
  同じ行を消してから「インストール準備ができました」に置き換える（並べて残すことは無い）——専用の
  アクションを新設するのではなく、既存の `ShowSettingsTab("updates")`/`OpenUrl(releaseUrl)` を
  再利用する（[error-design.ja.md](error-design.ja.md) の「通知センター」参照）。ダウンロードの
  失敗そのものは意図的に通知センターへは出さない——トレイの項目と Updates タブ（自身の「再試行」ボタン
  付き）が既に提示しており、ちょっとしたネットワークの不調のたびに `postNotification` を呼ぶのは
  有用というよりうるさいだけになる。

**完全性検証**は、GitHub Releases API 自身が返す `assets[].digest`（`"sha256:…"`）とダウンロード
したファイル自身の SHA-256 が一致することだけに全面的に依拠している。これは転送経路の破損や改竄されたダウンロード
は検出するが、**発行者の侵害は検出しない**: リリースを作成する GitHub アカウント／トークン自体が
侵害されれば、攻撃者がすり替えたアセットとその digest は互いに一致してしまう。この限界と、より
強い保証（例えば minisign/cosign の detached 署名）に何が必要かについては
[SECURITY.ja.md](../SECURITY.ja.md) を参照。

**条件付きリクエスト。** `ReleaseFeedSource` は各エンドポイントの `ETag` をメモリ上にキャッシュし
（`releases/latest` 用と `releases` 一覧用に 1 枠ずつ——`UpdateChecker` インスタンスは自身の
`currentVersion` が選んだ側しか呼ばない、というのは同クラス自身の KDoc の通り）、次回呼び出し時に
`If-None-Match` として送り返す。304 が返れば、空のボディを「何も見つからなかった」と誤解するのでは
なく、キャッシュ済みのパース結果をそのまま再利用する。あえて `local_settings.json` へは永続化して
いない（`FeedFetcher` の validator が `feeds` テーブルへ保存されるのとは対照的——下記「フィード
更新の効率化」参照）: `ReleaseFeedSource` は `UpdateChecker` の Koin `single` の一部としてアプリの
プロセス寿命全体で生き続けるため、インメモリキャッシュだけで実際に重要なケース（定期的なバック
グラウンド再チェックのたびに再取得・再パースするのを避けること）は既にカバーできており、再起動を
挟んだ稀なケースのためだけにリリースペイロードまで再起動をまたいで永続化する複雑さを追加する
価値は無いと判断した。

## フィード更新の効率化

`FeedFetcher` は `If-None-Match`（ETag）/ `If-Modified-Since`（Last-Modified）を送り、304 なら
新着なしとして空を返す。更新後の ETag / Last-Modified は `feeds` テーブルに保存する。

304 応答は `FetchedFeed.notModified` で区別され、`FeedRepository` は保存済みの検証子を書き換えない。
そのため次回も同じ条件付きヘッダを送れる。表示中で本文を待っている記事
（[sync-architecture.ja.md](sync-architecture.ja.md) の「本文」）が、フィードの示した新しい題名などを取り込めなかった間は
検証子を残さず、次回は条件付きヘッダを送らない。以後 304 が返ると、古い題名が残り続けるためである。

更新経路の `feeds` への書き込みはすべて「実際に値が変わったとき」だけに絞ってある。記事一覧クエリは
`feeds` を結合しているので、SQLDelight は `feeds` への書き込みのたびにこれを再実行する。何も変わらない
更新では書き込みも再クエリも発生しない。

`FeedRepository.refreshAll` は各フィードのネットワーク取得を**並行**（同時取得数を
`FEED_FETCH_CONCURRENCY` で上限）で行い、各フィードの DB 書き込みは、そのフィードの取得が
終わった時点で**直列**に適用する。そのため遅いフィードがあっても、取得済みのフィードの記事が
待たされることはない。購読数が多くても、更新にかかる時間は「全取得の合計」ではなく
「最も遅い取得」程度で済む。DB 書き込みは単一スレッドのまま（1 つのコルーチンがすべて適用する。
JVM の SQLite ドライバは文ごとに新しいコネクションを開くため、並行書き込みは競合しうる）で、
各フィードの記事は 1 フィードずつコミットされるため、更新の進行に合わせてリストに逐次表示される。
記事の準備のうち CPU を使う部分（各記事の HTML を検索用テキストに変換する処理）は、そのフィード自身の
取得コルーチン上で他のフィードと並行して行う。単一の書き込み側は、DB から必要なものを読んで書き込むだけで済む。
取得を始めてからコミットされるまでの状態にあるフィードは、最大 `REFRESH_PENDING_APPLY_LIMIT`
（同時取得数の 2 倍）件に制限する。これは `FEED_FETCH_CONCURRENCY` とは別の上限である。
取得したフィードは書き込みがコミットするまで解析済みの記事（と準備済みの検索用テキスト）をメモリに保持するので、書き込みが遅れた場合
（同期マージの書き込みロック待ちなど）は以降の取得を止めて待ち、購読数が多くても全フィードの内容が一度に
メモリに載らないようにする。書き込みが追いついている間はこの上限に達しないため、同時取得数は変わらない。
検索インデックスは、全フィードの適用が終わった後に 1 回だけ更新する。
まだ favicon のないフィードは、そのフィードの記事を書き込んだ後で favicon を探す（取得枠を別に取るので、
記事の反映を遅らせない）。見つからなかったフィードは `FAVICON_RETRY_INTERVAL_MS`（24 時間）の間は
探し直さない（記録は、メモリ上ではなく端末ローカルの設定 `faviconMissedAt` に持つ。Android は
バックグラウンドの更新の多くで新しいプロセスを起こすので、メモリ上だけの記録では次の更新が同じサイトをまた探してしまう）。見つかった favicon は、そのフィードが購読中で、かつまだ
favicon を持っていない場合に限って書き込む。
戻り値のフィードごとの結果はフィード順のまま。

各フィードは、更新が要求された時点（取得枠の順番待ちの間も含む）から記事のコミットまでの間、メモリ上でも追跡される
（`FeedRepository.refreshingFeedIds`）。更新のきっかけ（手動・引っ張って更新・バックグラウンド・
起動時）は問わない。フィード一覧はこれを行ごとの更新中インジケーターとして表示する
（[external-spec.ja.md](external-spec.ja.md) の「幅による適応レイアウトとタッチ入力」を参照）。`feeds` への書き込みは
記事一覧のクエリを再実行させるため、この状態は DB には書かない。

## 起動時タスク（`runStartupTasks` / `runAndroidStartupTasks`）

共有の5ステップからなるメンテナンスシーケンス——初回クラウド同期・フィード更新・キャッシュ削除・
アップデート確認・FTS heal——は1か所にまとまっており、commonMain の `domain/StartupMaintenanceTasks.kt`
の `runStartupMaintenance` がそれで、プラットフォームごとに重複実装されているわけではない。デスクトップの
`runStartupTasks`（`desktopMain/StartupTasks.kt`）はその前にデスクトップ固有の2ステップ——macOS の
translocated インストールの警告と、前回のアプリ内アップデートインストールが残した stale な
self-replace 成果物の掃除——を足すだけで、残りは `runStartupMaintenance` を呼ぶ。Android の
`runAndroidStartupTasks`（前述）にはデスクトップ固有のステップに相当するものは無く、代わりに同じ
`runStartupMaintenance` 呼び出しを `MaintenanceGate`（プロセスにつき1回限り、Worker とは同時に走らず、実行中の Worker を待つ）で
包むだけである（理由はそのファイル自身の KDoc を参照）:

1. クラウドプロバイダーに接続済みなら初回同期（`SyncRepository.sync(SyncTrigger.AUTOMATIC)`）——
   デスクトップは Dropbox / OneDrive / Google Drive、Android も同じ 3 種（ただし Google Drive は
   Play 開発者サービスが利用できる環境のみ）。起動時であっても前述の
   `SyncTrigger.AUTOMATIC` のゲートを迂回するわけではなく、`autoSyncSuspended` が真の間は、
   この呼び出しでダウンロードもマージもアップロードも行われない。
2. フィード更新とその新着記事通知。1 と 2 は `SYNC_THEN_REFRESH` 順の1回の `RefreshCycleRunner.run`
   サイクルとして実行されるため、その間の隙間も処理中として扱われる。
3. キャッシュ削除（`cleanUpArticleCacheAfterCycle`。前回から 24 時間以上経過時）。このシーケンスの間に
   プロバイダーに接続している（いた）場合は、その中で同期がクラウドの変更を受信したときだけ行う（[db-schema.ja.md](db-schema.ja.md) の
   「キャッシュ削除」を参照）。見送ったときは、次の起動でやり直す。
4. 自動/バックグラウンドのスケジュールでのアップデート確認（`checkForUpdateAndNotify`）。
5. FTS 全再構築（`maybeRebuildFtsIndex`、前回から 24 時間以上 かつ アイドル時のみ。下記）。

この5ステップのシーケンスとは別に、FTS テーブルの作成と、索引に欠けている行の投入を、プロセスにつき一度だけ行う。
`runStartupTasks` / `runAndroidStartupTasks` と並行して始まり、互いの開始を待たない。ただしデスクトップは、それを始める前にテーブルを
作り終えている。両者は索引の書き込みロック（`FtsManager.indexWriteMutex`）を共有する。欠けている行を投入している間は、索引を更新する
段階（何かを受信した同期、フィード更新、再構築）がその終わりを待ち、その後の段階も遅れる。ウィンドウの表示は、このどれも待たない:

- **デスクトップ。** `main.kt` が `application {}` の前にテーブルを作り（`FtsManager.createTable()`）、
  欠けている行の投入（`backfillSearchIndex()`）はアプリスコープで `runStartupTasks` と並行して best effort で起動する。行が多くても
  最初のウィンドウの表示を遅らせないためである。
- **Android。** `KeryxApplication.onCreate` はこれを共有のアプリスコープ `CoroutineScope` 上で
  fire-and-forget で起動する — `Application.onCreate` をブロックすると Android の全コールド
  スタートが遅延してしまうため。完了前の短い間に検索が実行された場合は、失敗するのではなく
  ヒット件数が少なめ（0件を含む）になるだけである。これは `AppStartup` の DB オープンが成功してから
  走るので、オープンが失敗したときは次のオープンを待つ。UI からの再試行か、`FeedRefreshWorker` である。
  ワーカーは更新の前に `AppStartup.openDatabaseAndAwait()` で DB を開く（失敗していたオープンもやり直す）。
  補完はそのワーカーと並んで走り、先に終わるとは限らないため、ワーカーは更新（索引付けにテーブルが要る）の
  前に自らテーブルを作る。これは best effort で、失敗してもサイクルは止めない（[error-design.ja.md](error-design.ja.md)
  を参照）。テーブルを自分で作ったときは、補完（`indexMissing()`）をアプリのスコープで始め、その完了は待たない。
  同期のリセット後などの長い補完で、更新と同期を遅らせないためである。どちらもアプリのスコープで動く。テーブルが
  できると以後の呼び出しは補完済みとみなすので、ワーカーの停止で、その 2 つの間に補完が止まってはならないからである。
- **Apple。** `KeryxSdk.start` がテーブルを作る（`FtsManager.createTable()`。best effort で、失敗はログに
  残す）ので、前面に許可アラートが出るなどしてシーンが active にならない起動でもテーブルはある。そのあと
  シーンが active になると `AppModel` が `prepareSearchIndex()` を呼び、欠けている行を補完する。
- **より軽量な版を呼ぶ理由。** ここで呼ぶのは、`indexMissing()` をいつも呼ぶものではなく、より軽量な
  `FtsManager.ensureIndexedIfTableAbsent()` である: `Application.onCreate` は `FeedRefreshWorker`
  を走らせるための `WorkManager` の起床でも実行される（プラットフォームの最短間隔 15 分なら
  1日最大 ~96 回。「Android での実装」節を参照）ため、`indexMissing()`
  の `O(記事数)` スキャンをそのたびに払うわけにはいかない。`ensureIndexedIfTableAbsent()` は
  テーブルが一度作成・バックフィルされた後は `sqlite_master` を1回引くだけの no-op になる。
- 新着記事の索引付けは、`RefreshCycleRunner` の更新 / 同期でのホットパス `indexMissing()` 呼び出しと、
  下記の日次再構築 heal で通常どおり継続される。

## FTS 全再構築の日次 heal（`maybeRebuildFtsIndex`）

hot path（フィード更新・同期マージ）は `FtsManager.indexMissing()` で新記事だけを増分投入する（全再構築はしない）。
そのため、本文が更新された既存記事の索引の古さを解消するため、全再構築を
**日次アイドル**に降格して実行する。`runStartupTasks`・`backgroundUpdateLoop` の各周回・
`runAndroidStartupTasks`・`FeedRefreshWorker` の各実行はいずれも `maybeRebuildFtsIndex` を呼び、
`local_settings.lastFtsRebuiltAt` の 24h ゲートと `ActivityCenter`（同期・更新が非実行で、更新 → 同期の一連の処理 `refreshCycleRunning` も
非実行。その更新と同期の間の一瞬も含む）の
アイドル判定を満たすときだけ `rebuildIndex()` を実行して `lastFtsRebuiltAt` を記録する。`'rebuild'` は原子的＋
`busy_timeout` 待ちのため、実行中の検索も 0 件にならない。詳細は
[sync-architecture.ja.md](sync-architecture.ja.md) の「FTS5 の扱い」。
