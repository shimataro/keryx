# テスト方針

[English](testing.md)

## 構成

- `commonTest/` — 純粋ロジックと Ktor `MockEngine` を使うテスト（パーサ、フェッチャ、URL リゾルバ、
  OPML、Dropbox ストレージ/認証、ローカル設定）。デスクトップターゲット上で動き、そこでは `expect` 宣言は
  desktop の `actual` に解決される（`AppDirs` を一時ディレクトリで利用可能。`FileIO` は kotlinx-io による共通実装）。
  Mac ではネイティブでも動く——下記の Apple ターゲットの項を参照。
- `desktopTest/` — 実際の SQLDelight ドライバ（`JdbcSqliteDriver`）が必要なテスト（スキーマ、記事 upsert、
  ATTACH マージ）。ヘルパーは `DbTestSupport.kt`（`inMemoryDb()`, `fileDb()`, `insertFeed()`）。`:shared` と `:composeApp` の両方のテストから使えるよう `:testing` モジュールに置いている。同じモジュールには `HoldingDispatcher.kt` もある。ディスパッチされた処理を止めておき、任意の時点で流せるコルーチンディスパッチャーで、コントローラや ViewModel のキャンセルのテスト（`OpmlTransferControllerTest`、`CloudSyncControllerTest`、`SettingsViewModelTest`）が、キャンセル済みのコルーチンを進ませずに、誰がそれを待つかを確かめるのに使う。さらに `AwaitCondition.kt`（`awaitCondition` / `awaitConditionBlocking`。`AWAIT_CONDITION_TIMEOUT_MS` でタイムアウト）もある。条件を専用のスレッド上で実時間でポーリングする（共有の `Dispatchers.Default` ではないので、先行テストがそこに残した処理に止められない）ので、`runTest` の仮想時間スケジューラでは進められない、実ディスパッチャー上の処理（HTTP エンジンのスレッドや `Dispatchers.Default`）を待てる。その場しのぎの `delay` / `Thread.sleep` のループの代わりに使う。`TestThreadDispatcher.kt`（`testThreadDispatcher(name)`）は、テスト側が完了をブロッキングで待つ間、テスト対象のコードに専用のスレッドを 1 本与える。テスト JVM 全体で共有される `Dispatchers.Default` ではなくこちらを使い（テスト後に閉じる）、先行テストが残した処理に遅らされないようにする。テスト自体がコルーチン（`runBlocking`）なら、並行させる処理は、テストのスレッド上で素の `launch` / `async` によって起動する。
  同ディレクトリには、実際に Composable をレンダリングして検証する Compose UI テスト
  （`androidx.compose.ui.test.runDesktopComposeUiTest`、JUnit4 ルール不要）も置く
  （例: `ArticleListPaneTest.kt`）。実 Skia/AWT レンダラが必要なため `commonTest` ではなく
  `desktopTest` に置く。
- **Apple ターゲット（`:shared` のみ）。** `commonTest` は `:shared:macosArm64Test` と `:shared:iosSimulatorArm64Test` として
  ネイティブでも実行される（どちらも Xcode のある Mac では `./gradlew build` に含まれ、Linux/Windows ではスキップされる）。
  そのため共通テストで JVM の API を使ってはならない——一時ファイルは `:testing` の `tempFilePath()`/`tempFileWith()`
  （kotlinx-io）を使い、本当に JVM が必要なテストは `desktopTest` に置く。`appleTest/` には Apple の actual でしか確かめられないもの
  を置く——`AppleDatabaseTest`（システム SQLite 上の NativeSqliteDriver、FTS5 trigram 検索、実際のマージ）、
  `ApplePlatformTest`（gzip、ダイジェスト、ファイル）、`KeryxSdkTest`。`macosTest/` には `KeychainTokenStorageTest` を置く：
  Kotlin/Native は iOS のテストをアプリバンドル外の裸の実行ファイルとして動かすのでキーチェーンが存在しない
  （`errSecNotAvailable`）が、macOS ではログインキーチェーンに届く（ランダムで後片付けするサービス名を使い、
  `works.merc.keryx` には触れない）。**Apple のテストから、上書きしていない `AppDirs.appDataDir()` に触れてはならない**——
  macOS ではユーザーの実データ `~/Library/Application Support/Keryx` を指す。`KeryxSdk.start` に `dataDirectory` を渡すか、
  `DatabaseDriverFactory().createDriver(dir)` でドライバを作ること。
- `androidDeviceTest/` — Android 実機の SQLite やプラットフォーム API を必要とし、プレーンな JVM
  ユニットテストとしては実行できない計装テスト（`.claude/rules/android-sqlite-bundling.md` 参照）。
  実機または起動中のエミュレータが必要。このソースセットは 2 つのモジュールにあり、それぞれ自前の
  ヘルパーを持つ（デバイステストのソースセットはモジュールをまたいで共有できない）。どちらにも
  `androidUnitTest`/`androidHostTest` ソースセットは存在しない — デバイスか Robolectric（現状未導入の依存）
  のどちらか無しには JVM 上でテストできない Android 固有ロジックしか無いため。各テストは Android 固有の
  差異が出うる箇所に絞る:
  - `shared/src/androidDeviceTest/` — DB の計装テスト。新しい DB の計装テストはここに置く。ヘルパーは
    `AndroidDbTestSupport.kt`（`createSchemaDbFile()`。`DbTestSupport.kt` の `fileDb()` に相当するが、
    本番と同じスキーマ導入経路である実際の `AndroidSqliteDriver` 経由で作成する）。
    - `DatabaseMergerDeviceTest.kt` — スキーマバージョンガード、
      マイグレーション経路、バンドルされた `requery` SQLite（ネイティブライブラリ）に対するマージ
      動作。`desktopTest` のスイート全体を移植するものではない——マージ SQL 自体
      （`MergeSql`）は純粋ロジックであり、既に `desktopTest` 側でカバーされているため。
    - `TransportConnectionsDeviceTest.kt`、`BodyUploaderDeviceTest.kt` — 同期が送るファイル。`CursorWindow` を超える本文と、
      そのためにライブ DB を読む間も読み手を締め出さないこと。前者は `TransportFixture`（`testing/src/sharedFixture`）の
      シナリオを実行し、desktop と Apple では `commonTest` の `DeltaExporterPlatformTest` が同じものを実行する。
    - `MergeFailureClassificationDeviceTest.kt` — 例外**クラス**ベースの失敗分類（Android の
      `SQLiteException` は数値エラーコードを持たない。デスクトップの `DatabaseMerger` は JDBC ドライバの
      `resultCode` を読む点と対照的）、および `NoOpDatabaseErrorHandler` の回帰確認（バンドル SQLite の
      既定エラーハンドラは破損と判定した DB ファイルを削除する。AAR の逆アセンブルで確認済み）。
  - `composeApp/src/androidDeviceTest/` — 他に置き場のない `androidMain` 専用ロジック。ヘルパーは
    `AndroidTestSupport.kt`（`testContext()`）。
    - `data/cloud/KeystoreTokenStorageDeviceTest.kt` — `KeystoreTokenStorage.save()` のフォールバック
      経路を実際の Android Keystore に対して検証。
    - `platform/FilePickerDeviceTest.kt` — Storage Access Framework のファイルピッカーの書き込み失敗経路
      （どのプロバイダーもストリームを開けない場合の `ContentUriPickedFile.writeText`）。
    - `platform/AndroidAuthorizationHostDeviceTest.kt` — `AndroidAuthorizationHost` が Activity へ渡す
      同意画面リクエストのスロットの寿命。

- `androidGms/src/test/` — 通常の JVM ユニットテスト（`:androidGms:testDebugUnitTest`、
  `./gradlew build` に含まれる）: `PlayServicesGoogleDriveAuthTest.kt` — Play 開発者サービスによる
  Google Drive の認可結果。要求したスコープの一部しか許諾されなかったケースを含む。`tokenFrom` は
  Play 開発者サービスにも `AuthorizationResult` にも触れないので、端末は不要。

- `androidApp/src/androidTest/` — `androidx.compose.ui.test.junit4.v2.createComposeRule` を
  ホストできる、実際の Android アプリケーションモジュールを必要とする計装 Compose UI テスト
  （例: `nativeContextMenu` の Android `actual` の長押しジェスチャ方針を検証する
  `NativeMenuAndroidGestureTest.kt` — 行に埋め込まれたプレーンな `clickable`（タグ行のカラー
  ドットなど）が、消費ループが `PointerEventPass.Initial` に移る前は、確定した長押しが離された
  際に自分のタップを重ねて発火していた回帰も含む。`ui/common/KeryxSearchBar.kt` の Android `actual` を検証する
  `KeryxSearchBarAndroidTest.kt` ——ここには `desktopTest` では一切検証できない M3 固有のリスクがある:
  編集可能な入力欄の `SearchBarDefaults.InputField` は、文字サイズ設定でテキストが最小高 56dp を
  超えて拡大されてもクリップしてはならず、これを最大（1.4倍）設定で確認している。`ui/common/KeryxSettingRow.kt`
  の Android `actual` のトグル意味論を検証する `KeryxSettingRowAndroidGestureTest.kt` ——プレーンな見た目の
  確認では捕まえられない `Role.Switch`／チェック状態の回帰）。`composeApp` 自体は
  Android **ライブラリ**モジュール
  （`com.android.kotlin.multiplatform.library`）でありアプリケーションではない——その計装テスト
  （上記の `androidDeviceTest`）は Compose UI ツリーを必要としない `androidMain` 専用ロジックに
  絞っているため、Compose を実際にレンダリングするテストは、実際に Android アプリケーションである
  唯一のモジュールであるこちらに置く。

- `appleApp/KeryxTests/` ——SwiftUI アプリ自身に対する Swift Testing（`import Testing`、
  `@Suite`/`@Test`/`#expect`）で、上記の `:shared` の Kotlin `appleTest`/`macosTest` とは別物。
  **単体で完結する（アプリに寄生しない）テストバンドル**——`project.yml` はこのターゲットに
  `dependencies: [{target: Keryx}]`/`TEST_HOST` を宣言していない。`supportedDestinations: [macOS,
  iOS]` のターゲットに寄生するテストバンドルには、実在する XcodeGen/Xcode のバグがある：ビルド対象が
  macOS であっても `TEST_HOST` のパス計算は iOS 流のフラットな `Keryx.app/Keryx` レイアウトを
  使ってしまい、macOS の実際のバンドルは実行ファイルを `Keryx.app/Contents/MacOS/Keryx` の下に
  ネストするため（[app-architecture.ja.md](app-architecture.ja.md) の「`appleApp/` の Xcode
  プロジェクト」参照）。アプリに寄生しないということは、これらのテストが `AppModel`/`HomeView` を
  直接動かせないということでもある——代わりに、テストに必要なロジックだけの Swift ファイルを
  `appleApp/project.yml` のテストターゲット自身の `sources:` に列挙し、アプリをホストせずに検証する。
  例えば `OpmlTransferObservable.swift` や `SidebarModel.swift` といった `Bridge/` のファイルや、
  `Home/FeedListSelectionEquality.swift` で、実行中の `KeryxSdk` ではなくフェイクや既知の値を与える。`KeryxShared.xcframework` は静的リンクしている
  （`project.yml` のこのターゲット自身の `dependencies:`）ため、Kotlin の sealed 型の値を
  実際に組み立てて比較するテストも書ける——`FeedListSelectionEquality.swift` の
  `ArticleFilter`/`FeedListRowSelection`/`DropBoundary` の比較・キー生成関数をこの方法で検証する
  `FeedListSelectionEqualityTests` を参照。実行は
  `xcodebuild -scheme Keryx -destination 'platform=macOS' test`（[build.ja.md](build.ja.md) の
  「SwiftUI アプリ（`appleApp/`）のビルド」参照）。
  アプリなしで実際の AppKit のビューを載せる macOS 専用のスイートが 1 つある。`SidebarDropGuardTests` は、
  サイドバーと同じ形の `List` を画面外のウィンドウに載せ、テスト用の `NSDraggingInfo` でドロップを送る。
  サイドバーのドロップのガードが SwiftUI の内部について前提としていることを確かめるので、それを変える新しい
  SDK や macOS は CI で落ちる。[known-issues.ja.md](known-issues.ja.md) の「macOS: フォルダーをフォルダーの
  間に落とすと SwiftUI の中でクラッシュする」を参照。
  `SharedLinkInboxTests` は共有拡張の受信箱（`Platform/SharedLinkInbox.swift`）を一時ディレクトリーで動かし、
  取得の途中に書かれる共有を `beforeClaim` フックで、削除の失敗を `removeItem` で、2 回の共有の間に戻された時計を
  `now` で強制する。`beforePublish` フックでは、共有が受信箱に入るまで連番のロックを持ち続けることを確かめる。
  読み取りの失敗は `readItem` で両方向に強制する：失敗した新しい共有は次の取得で取得され、失敗した古い共有は、新しい
  共有が処理済みになった後で捨てられる——処理済みの印を書けないときも同じで、連番のファイルが失われた後でも新しい
  共有は取得される。
  `SharedLinkInboxTests` は、確定済みの購読が共有の順にリンクとは別に取得され、処理済みの印で捨てられず、反映した後は
  再び取得されないことも確かめる。`SharedSubscriptionApplierTests` は、受信箱と SDK を差し替えて
  `App/SharedSubscriptionApplier.swift` を動かし、購読を continuation で止めて処理中の 2 回目の呼び出しを強制する。
  あわせて、書き戻したリンクの新しい連番、取り消された購読、書き戻しの失敗、セットアップ前のアプリ、複数の失敗を表示を待つリンクを
  置き換えずに 1 件ずつ書き戻すこと、受信箱に無い項目の
  記録が購読の前に消されること、その失敗が購読を止めないことを確かめる。`SharedSubscriptionsTest`（`desktopTest`）は、
  購読を解除したフィードが戻ってしまう順番——項目を購読し、フィードの購読を解除し、同じ項目をもう一度反映する——を強制し、
  フィードが解除されたまま残ること、取得の失敗や取り消された書き込み（記事の INSERT を中止するトリガー）では記録が残らない
  こと、一部だけ失敗した項目の再試行では失敗したものだけを取得すること、記録が切断のあとも残ることを確かめる。
  `AddFeedLinkDeliveryTests` は、共有と `feed:` リンクが通る 1 つの受け渡し口（`App/AddFeedLinkDelivery.swift`）を、
  アプリの起動を待たせたまま動かし、起動前に届く共有と `feed:` リンクを両方の順番で試す。`SidebarDialogStateTests` は、
  通知センターやタグの色選択を含め、どのシート、ポップオーバー、アラートも「フィードを追加」シートへのリンクを待たせることと、
  タグが消えた（削除された、またはマージで ID が変わった）色選択は忘れられ、何も待たせないことを確かめる。

新しいテストは対象コードと同じ相対パスに置く。

## 規約

- フレームワーク: `kotlin.test`（`@Test`, `assertEquals`, `assertIs`, `assertTrue`, `assertFailsWith`）。
  コルーチン: `kotlinx.coroutines.test.runTest`。
- HTTP: Ktor `MockEngine` + `respond(...)`。クライアントは本番 DI と同じ設定
  （`followRedirects=false`, `expectSuccess=false`, フェッチャは `install(HttpTimeout)`）で組む。
- 時刻は `Clock { fixedMillis }`、スケジューリングは `SyncScheduler {}` でフェイクする。
- マージは `platform/DatabaseMerger.merge(...)` を 2 つの `fileDb()` に対して呼んで検証する
  （生コネクションでマージする前に SQLDelight ドライバを close する）。マージ失敗の分類
  （破損／非互換なクラウドDBか、一時的／アプリ側の失敗かの判別。[sync-architecture.ja.md](sync-architecture.ja.md)
  「マージ失敗の分類」参照）も同じ方法で検証する: `SyncMergerTest.kt` の
  `mergeThrows*`／`mergeDoesNotClassify*`／`mergeRethrows*` 系テストが、手作りしたクラウドDBファイル
  （外部スキーマ、実スキーマの `NOT NULL` 制約を外した `feeds` テーブル（実スキーマなら
  違反するデータを保持できる）、バイトを改変した破損ファイル、ローカルより新しい `PRAGMA user_version`）
  に対して `merge` を直接呼び、投げられる例外の型を検証する。`UNIQUE(url)` を外した `feeds` テーブルは、もう
  違反のケースではない: 畳み込んだ転送ファイルはそうした重複を正当に持ちうるので、
  `duplicateUniqueKeysInsideCloudMergeOntoTheSmallestId`
  が、マージがそれらを 1 つのフィードの同一性として記録し、その最小の id へ畳むことを検証する。手作りのファイルは現行スキーマのすべての列（`articles.body_updated_at`
  を含む）を持たなければならない。そうでないと、検証したいケースに届く前に、検証で破損と判定される。`SyncRepositoryTest.kt` はクラウドファイルの分類を
  `sync()` 経由でエンドツーエンドに、`DatabaseMergerTest` は転送モード（`mergeTransport`: ファイルにローカルの
  マイグレーションを行わないこと、新しい `user_version` が `SchemaVersionException` になること、転送用の表が欠けて
  いれば非互換になること）を検証する。判定そのものは純粋関数で、commonTest の `MergeFailureClassifierTest`
  が検証する（カテゴリごとの判定と、`mainRuledOut` の V0／遅延再実行／V1 の各ケース）。各プラットフォームの
  `actual`（トランザクション内の外部キーチェック、失敗した文からの遅延再実行、生存確認、クラウドファイルの
  `quick_check`）は、それぞれの SQLite に対して `DatabaseMergerTest`（desktop）、`AppleDatabaseTest`（Apple）、
  `MergeFailureClassificationDeviceTest`（Android、`androidDeviceTest`）が検証する。
- `androidx.lifecycle.ViewModel`（`viewModelScope` は `Dispatchers.Main.immediate` 依存）のテストは
  `@BeforeTest` で `Dispatchers.setMain(StandardTestDispatcher())`、`@AfterTest` で `Dispatchers.resetMain()`
  を呼ぶ（`HomeViewModelTest.kt` が最初の導入例）。`StateFlow` が `SharingStarted.WhileSubscribed(...)`
  の場合、テスト側で明示的に `collect` して購読を開始しないと値が更新されない点に注意。
- 実際の `HomeViewModel` を必要とする Compose UI テストは、自前の `try`/`finally` ではなく必ず
  `ui/home/ComposeHomeViewModelTestSupport.kt` の `ComposeUiTest.useHomeViewModel(driver, db) { fixture -> … }`
  を経由すること。`HomeViewModel` の DB 購読は `SharingStarted.Eagerly` なので、`viewModelScope` を
  `cancelAndJoin` せずに driver を閉じると、EDT にキューされていた継続が閉じた接続に対して再開してしまう
  ——この未捕捉例外は、たまたま次に走った**別の**テストで `kotlinx.coroutines.test.UncaughtExceptionsBeforeTest`
  としてフレーク的に表面化する。`ComposeUiTest.waitForIdle()` はここでは役に立たない
  ——Compose 自身のテストクロックを進めるだけで、AWT のイベントキューは一切汲み出さない。
- `SyncRepository` のような `CloudStorage` を直接扱うクラスは、HTTP 層をモックする代わりに
  `CloudStorage` インターフェースを手製フェイク（インメモリ Map + rev 管理）で差し替えて検証する
  （`SyncRepositoryTest.kt` 参照）。`DropboxStorage`/`DropboxAuthManager` 自体のテストは従来どおり
  Ktor `MockEngine` で HTTP 層をモックする。
- `runTest`（仮想時間）と Ktor `MockEngine` の `HttpTimeout` や実ソケット I/O を組み合わせると、
  タイムアウトが誤検知されて flaky になることがある。該当するテストは `kotlinx.coroutines.runBlocking`
  （または実時間ポーリング）に切り替える（`FeedFetcherTest.kt`, `FeedRepositoryTest.kt`,
  `OAuthConnectFlowTest.kt` 等の実績あり）。唯一の安全な例外は、`MockEngineConfig.dispatcher` にテスト自身の
  `StandardTestDispatcher(testScheduler)` を渡し、ハンドラが**中断せずに**応答する `MockEngine` である
  （`HomeViewModelTest` の `fetcherWith(engineDispatcher)`）。この場合フェッチはテストスケジューラ上で再開するので、
  `advanceUntilIdle()` で決定的に進められる。ゲートで待つハンドラは実 IO ディスパッチャのままにすること——
  仮想時間では、待っている間にリクエストのタイムアウトが発火してしまう。
- **同一の `StateFlow` を 2 つのコレクタで観測し、その列が一致することをアサートしてはならない。**
  `StateFlow` は conflating で、「最新値が届くこと」しか保証しない。中間値は**コレクタごとに独立に**
  間引かれる。したがって 2 本の記録列の比較は、「一方だけ間引かれる」ことが起きないほど速いマシンで
  しか成立せず、低速・低コア数の CI ランナーでは落ちる（実測: `windows-latest`（2 コア）の
  `UpdateRepositoryTest.everyCollectorObservesTheSameSharedStateProgression` が、2 本のリストを
  `assertEquals` で比較していた当時に落ちた）。代わりに、各記録列がその実行で発生する唯一の正典列の
  **部分列**であること（同ファイルの `assertSubsequenceOf`）を、各状態が運ぶペイロードまで含めて
  アサートし、両者が同一の最終値に収束することを確認する。付随して 2 点: `flow.value` ではなく
  **コレクタ側**が最終値に到達するのを待つこと（コレクタは別スレッドで動くので `flow.value` に遅れる）。
  記録先はスレッドセーフなリスト（`CopyOnWriteArrayList`）にすること —— `Dispatchers.Default` から
  追記し、テストスレッドから読む素の `ArrayList` には両者間の happens-before がない。
- **レースの修正に対するテストは、インターリーブを強制して作る。時間窓に当たるのを期待しない。** ループや
  `delay` / `Thread.sleep`、失敗するまでの繰り返し実行は、タイミングの違うマシンでは何も証明しない。各処理をクリティカルな
  地点で止め、レースが表に出る順に流す。`desktopTest` では `HoldingDispatcher` と `testThreadDispatcher` を使う（どちらも
  `testing/src/desktopMain` にあるため `desktopTest` 専用）。`commonTest` では `CompletableDeferred` のゲート（クリティカルな
  地点でそれを待って suspend する fake）と `StandardTestDispatcher` を使う。制御するのは各処理が *いつ* 走るかであり、テスト対象の
  同期機構そのものを置き換えてはならない。修正なしでテストが失敗することを確認する —— 修正の有無にかかわらず通るレースのテストは何も
  カバーしていない。「現実には起きない」ほど狭い窓でも、このテストを書く（`.claude/CLAUDE.md` の「Error handling and race
  conditions」を参照）。
- **Compose の画面を作らずに `snapshotFlow` を試すテストは、`Snapshot.withMutableSnapshot { … }` の中で状態を変える。** この方法
  では、戻る前に呼び出したスレッドで通知が届く。普通に書き換えてから `Snapshot.sendApplyNotifications()` を呼ぶと不安定に
  なる: 同じ JVM で Compose の画面テストが一度でも動くと、それ以後は Compose の `GlobalSnapshotManager` も、書き換えの
  たびに UI スレッドから通知を送る。そちらが先に変更を受け取ると、テスト側の呼び出しは、フローに知らせが届く前に戻って
  しまう。失敗するのは全体を実行したときだけで、単独では失敗しない（`ReaderNeighbourHoldTest` の `applyState`）。
- 実スレッドで DB への並行書き込みを行うテストは `inMemoryDb()` ではなく `fileDb()` を使うこと —— 前者は全呼び出し元を、同期機構を持たない 1 本の共有 JDBC コネクションに固定するため、実スレッド 2 本で SQLDelight のトランザクション管理そのものが壊れ得る。
- **記事の表示判定。** 記事を表示するかは
  `(deleted_at IS NULL OR is_starred = 1 OR COALESCE(cached_at / 86400000 > deleted_cached_at / 86400000, 0))` で決まり（[db-schema.ja.md](db-schema.ja.md)
  の「articles」参照）、その判定はすべて共通の規則を通す: `articles.sq` のクエリはこの条件をそのまま書き、Kotlin の
  生の SQL は `articleVisibleSql` を、Kotlin のコードは `Articles.isVisible` を使う（`data/local/ArticleVisibility.kt`）。
  機械的に守られているのは `.sq` の側だけである（`ArticleVisibilityQueriesTest` は、許可リストの外で `deleted_at IS NULL`
  を単独で使うと失敗する）。生の SQL と Kotlin のコードには検査がない: どちらも記事の `deleted_at` と feed の
  `deleted_at` を型で区別できないので、走査しても feed の判定ばかりを検出してしまう。そこで記事を絞り込む変更は、
  スター付きかつ削除済みの記事（または、より後に見えたことで削除が取り消された記事）を表示されるものとして扱うことをテストで確かめる——`FtsSearchTest`、
  `ArticleContentCacheTest`、`FtsManagerTest` の `indexMissingAndTheDailyRebuildIndexAStarredDeletedArticle` が例である。
- 新規の Android Compose UI 計装テストは `androidApp/src/androidTest/` に置く（`composeApp` は
  ライブラリモジュールなので、その計装テストはアプリケーションモジュール側に置く — 上記「構成」
  参照）。バンドルされた `requery` SQLite に依存する DB テストは
  `shared/src/androidDeviceTest/` に置き、デバイスを必要とするそれ以外の `composeApp` の `androidMain`
  専用ロジックのテストは `composeApp/src/androidDeviceTest/` に置く。**`androidUnitTest`/`androidHostTest` ソースセットは
  存在しない**（Robolectric 未導入）— たまたま Android 固有クラスに実装されている純粋なロジックは、
  `domain/BackgroundRefreshSchedule.kt`（`BackgroundRefreshScheduleTest.kt` で検証済み）のように
  `commonMain` へ切り出し、`commonTest` から検証する。

## `Result<T>` のテスト方針

成功（`Result.Ok`）と失敗（`Result.Err`）の両分岐をテストし、失敗時は具体的な `KeryxException`
サブタイプを検証する（`FeedTimeoutException`, `FeedNotFoundException(isGone=…)`,
`SyncConflictException`, `CloudAuthException`, `FeedDiscoveryException` など）。

## 実行

1 件だけ意図的に `@Ignore` しているテストがある。`ArticleReuseCrashRepro` は Compose 側の未修正の
不具合を再現するものだが、再現するのは緩和策適用前の構成の `ArticleRow` に対してだけである。現在の行では
不具合の有無にかかわらず成功するので、通常の実行では何も分からない。Compose 更新後に修正されたかを
確認する手順は [known-issues.ja.md](known-issues.ja.md) を参照。

```bash
./gradlew :shared:desktopTest :composeApp:desktopTest
```

`:shared:desktopTest` は、テストクラスを最大 2 つ、それぞれ別の JVM で同時に実行する（`shared/build.gradle.kts` の
`maxParallelForks`）。そのため、ここのテストは、ほかのテストが使いうるパスに書き込んではならない。ディレクトリを受け取る
もの（`SyncRepository` の `tempDir`・`dataDir`）には専用のものを渡すか、`File.createTempFile` を使う。Gradle はクラスを
名前順に 2 つの JVM へ交互に割り振り、1 つのクラスは分けない。そのため、とても長いクラスが 1 つあると、終わり際に
もう一方の JVM が空く。シミュレーションを、名前が隣り合う 2 つのクラスに分けているのはこのためである。

Android には計装テストスイートが 3 つある。CI に組み込まれていないものもあるので混同
しやすい:

| スイート | タスク | 対象 | CI |
| --- | --- | --- | --- |
| `shared/src/androidDeviceTest/` | `:shared:connectedAndroidDeviceTest` | 実際のバンドル SQLite に対する `DatabaseMerger` | ✓ ブランチへの push ごと（`android-instrumented-test` ジョブ。下の行と同じエミュレータ上） |
| `composeApp/src/androidDeviceTest/` | `:composeApp:connectedAndroidDeviceTest` | 他に置き場のない `androidMain` 専用ロジック（SAF の書き込み、Keystore のトークン保存、同意画面リクエストのスロット） | ✗ ローカルのみ |
| `androidApp/src/androidTest/` | `:androidApp:connectedGithubDebugAndroidTest` | Compose UI（長押しジェスチャ、検索バー） | ✓ ブランチへの push ごと |

2 つの `androidDeviceTest` スイートは実機または起動中のエミュレータが必要 — AVD（`<name>`）の
作り方は [setup.ja.md](setup.ja.md) を参照:

```bash
$ANDROID_HOME/emulator/emulator -avd <name> -no-snapshot -no-boot-anim &
./gradlew :shared:connectedAndroidDeviceTest :composeApp:connectedAndroidDeviceTest
```

（タスク名は AGP 9 の `com.android.kotlin.multiplatform.library` プラグイン自身の
`withDeviceTestBuilder` DSL に由来する — 将来の AGP リリースで名称が変わった場合は
`./gradlew :composeApp:tasks --all | grep -i device` で確認する）。2 つのうち `ci.yml` に組み込んで
いるのは `:shared:connectedAndroidDeviceTest`（`android-instrumented-test` ジョブ）だけで、
`:composeApp:connectedAndroidDeviceTest` は組み込んでいないため、ローカル実行のみ。

`androidApp` 自身の計装テストスイート（Compose UI のジェスチャテスト。上記の
`androidApp/src/androidTest/` を参照）は、通常の `com.android.application` のタスク命名を使う——
`androidApp` には `github`/`play`/`fdroid` の product flavor があるため、タスク名も flavor 修飾される
（`build.ja.md` の「Android (APK / AAB)」を参照）:

```bash
$ANDROID_HOME/emulator/emulator -avd <name> -no-snapshot -no-boot-anim &
./gradlew :androidApp:connectedGithubDebugAndroidTest
```

CI で実行する（そしてローカルでも実行すべき）のは `github` だけ——このスイートは flavor 固有の
挙動を何も検証していない: **debug** ビルドに限れば、flavor の違いは
`REQUEST_INSTALL_PACKAGES` マニフェスト権限の有無、`fdroid` のアプリ内アップデート確認オプトアウトの
meta-data、Play 開発者サービスをリンクするかどうかだけである（release ビルドは署名鍵も異なる——
`build.ja.md` の「Google Play への公開」参照——が `androidComponents` が差し替えるのは
`playRelease` だけで debug バリアントには一切触れないため、この debug 専用スイートには無関係）。
そもそも `connectedPlayDebugAndroidTest` にフォールバックする先すら無い:
`androidApp/build.gradle.kts` が `playDebug` と `fdroidDebug` バリアント自体を無効化しているためで（`githubDebug`
がすでにカバーしていない、デバッグビルド固有の検証対象は無い——同ファイル自身のコメント参照）、
`connectedAndroidTest`（flavor 指定なし）は今では唯一残るデバッグバリアントである `githubDebug`
のみを実行する。

「`github`/`play` の **release** マニフェストの違いがその権限*だけ*である」こと —— そして `fdroid` が
その権限も、`SELF_UPDATE_CHECK` のオプトアウト以外のものも持たないこと —— 自体は、`ci.yml` の
「Verify REQUEST_INSTALL_PACKAGES is github-only (Linux)」ステップがブランチへの push のたびに検証している。
`:androidApp:processGithubReleaseManifest`/`processPlayReleaseManifest`/`processFdroidReleaseManifest`
を実行し、**マージ後の**マニフェスト 3 つを grep するので、flavor のソースセットではなく AGP が実際に生成したものに対する
アサーションになる。マージ後であることが重要で、どちらの flavor の `AndroidManifest.xml` も変えずに
推移的なライブラリのマニフェストが `play` 側へこの権限を復活させることがあり得る——そしてそれこそが
Google Play に弾かれるケースである。このチェックはマニフェストのみを対象とし、release
バリアントの署名鍵については（その目的上）何も検証しないし、検証する必要もない。

`fdroid` flavor の契約のもう一方 —— Google Play 開発者サービスを含まないこと —— は次のステップ
「Verify the fdroid flavor has no Google Play services (Linux)」が検証する:
`:androidApp:dependencies --configuration fdroidReleaseRuntimeClasspath` を解決し、
`com.google.android.gms`、`com.google.firebase`、`:androidGms` のいずれかが現れたら失敗にする。
ローカルでも同じコマンドと `grep` で再現できる。`github` のクラスパスには現れ、`fdroid` のには
現れないのが正しい。

`androidDeviceTest` と同様、これも `./gradlew build` には含まれない — アプリケーションモジュールの
AGP の `build` ライフサイクルは `androidTest` ソースセットに対して静的解析タスクの
`lintAnalyzeDebugAndroidTest` のみを実行し、`compileDebugAndroidTestKotlin` /
`assembleDebugAndroidTest` は実行しない。ただし `.github/workflows/ci.yml` の
`android-instrumented-test` ジョブがブランチへの push ごとにこのスイートを実行している。

プロジェクト全体で見ると——

- 上記の Android の 3 つの計装テストスイートに加えて、`commonTest`/`desktopTest`（上記の `./gradlew :shared:desktopTest :composeApp:desktopTest` で実行）がパーサ、フェッチャのリダイレクト/304/404/410/タイムアウト/ディスカバリ、OPML、Dropbox ストレージ/認証、PKCE、OAuth ループバックサーバ、マージ（後勝ち・OR マージ・衝突ガード・FK ガード）、スキーマ、ローカル設定、記事 upsert、URL リゾルバ、日時パーサ、Result、Repository 層（Article/Feed/Tag/Settings）、CloudSession、NotificationCenter、IdGenerator、SyncRepository、どの UI（SwiftUI 版を含む）からも再利用できる共有の `presentation/` state holder——`HomeViewModel`、`SetupController`、`CloudSyncController`、`PreferencesController`、`OpmlTransfer`、`OpmlTransferController`、`NotificationAlerts`、`FeedListExpansion`、`SelectionReadIntents`、`DerivedStateFlow`、`computeMenuUiState`、`isDuplicateFolderName`/`isDuplicateTagName`——を、それぞれ本体のすぐ隣（例：`CloudSyncControllerTest.kt` は `presentation/settings/CloudSyncController.kt` の隣）で `:shared` 自身の `commonTest`/`desktopTest` として直接テストしていること、加えて存在する場合は各 UI 自身の薄いラッパー（composeApp の `SettingsViewModel`/`NotificationCenterViewModel` は共有コントローラへ委譲し、その委譲部分と、Compose 側だけに残るもの——アプリ内アップデータと OPML のファイル選択/ビジー状態——だけをテストする。例えば `SettingsViewModel` の OPML インポート/エクスポート経路——構築したドキュメント/読み込んだファイルがピックしたパスと往復すること、ローカライズ済みのリクエスト内容が `FakeFileSelector` に渡ること、キャンセル、そしてドキュメントの構築/書き込み/取り込み処理が EDT ではなく注入したディスパッチャ上で実行されることを含む）
- Linux/macOS/Windows のファイルダイアログのバックエンド分岐（`FilePickerTest`：`defaultFilePickerBackend` の OS 判定、`FileNameExtensionFilter` と一致する拡張子述語——ディレクトリを accept することを含む——、上書き確認の解決、ダイアログの親ウインドウ選択）
- フィード一覧のドラッグ&ドロップの書き直し（`HomeCommonTest.kt` の `parseFeedListDragSourceKey` で純粋なキー解析ロジックを、`FeedListDragTest.kt` で実際にレンダリングしたコンポーザブルに対して `performMouseInput`/`performKeyInput` を使う実際のエンドツーエンドのジェスチャーをカバー——フィードを別のフィードの上にドラッグして永続化された順序を検証、しきい値未満の移動でも選択は効くケース、フォルダーヘッダー/タグ行へのドロップ、ドラッグ中に右クリックが来てもコンテキストメニューが開かずドラッグも中断されないこと、ゴーストオーバーレイの表示/非表示のライフサイクル、Escape によるキャンセル、フォルダー同士の並べ替え、ペインの水平方向の範囲を越えて押し出されたドラッグが行の高さと一致していても有効なドロップ先と判定されずドロップも適用されないこと）
- フィード一覧の行内リネーム編集（`commonTest` の `InlineRenameValidationTest` で「空欄はエラーではないが確定もできない」という共有バリデーション規則を、`HomeCommonTest.kt` で `toInlineEditTarget` を、`FeedListInlineRenameTest.kt` で実際にレンダリングしたコンポーザブルに対するエンドツーエンドの挙動をカバー——F2 で編集を開始し Enter で確定、Escape と「×」アイコンでのキャンセル、blur による確定、フォルダー名の重複が Enter をブロックし blur では静かに元へ戻ること、フォルダー名の空欄が単に確定不可であること、フィード名を空欄で確定すると `custom_title` がリセットされフィード自身のタイトルが `placeholder` に出ること、タグのリネームが色に触れないこと、タグの色ドットのポップオーバーがリネーム中かどうかに関わらず即座に色を反映すること、Feed メニューの `RenameFeed` コマンドが現在の選択に対して編集を開始すること）
- 名前とタイムスタンプを並べるメタ行（`ArticleRowMetadataTest`：フィードタイトルが長くても省略されるのはタイトル側だけで、記事カードのタイムスタンプは幅を奪われず行の右端に揃ったまま表示される。`ArticleMetaTextTest`：`articleMetaText` が著者とタイムスタンプを結合すること、および null または空白のみの著者名を除去し先頭に区切りが残らないこと）
- 記事リーダーのネイティブ WebView（`ArticleWebViewHtmlTest`：`extractLinks`、および 3 つの文書ビルダー `wrapArticleHtml`／`articleNoContentHtml`／`articlePlaceholderHtml`——すべての文書が同じ `<style>` ブロックを共有し、テーマの色・フォントスケールで塗られるためどれもデフォルトの白いページを一瞬出せないこと、共有 `<style>` ブロックが宣言する `color-scheme` が生のチャンネル値ではなく `ArticleHtmlTheme.surface` の相対輝度でライト/ダークを選ぶこと（閾値を両側から挟んで固定し、プレースホルダーにも適用されること）、`::-webkit-scrollbar`／`scrollbar-width`／`scrollbar-color` のルールが一切出力されないこと、を含む。`ArticleDetailLoadGuardTest`：`shouldLoadArticleHtml` のリロード判定——プレースホルダー／本文なし状態が実記事と WebView を共有するため、記事 ID ではなく描画された文書の文字列をキーにしていること、および `newReaderWebViewState` がライブラリに文書を渡さず、リーダーの読み込ませが各文書の唯一の読み込みになること。`ReaderWebViewReadinessTest`（desktopTest）：デスクトップの `isReaderWebViewReady`。`ArticleDetailPaneTest`：リーダーが常にコンポーズされたままであること、選択状態が変わってもその計測済みバウンズが動かないこと、および未選択時、または選択中の記事に URL が無い場合にツールバーが非表示ではなく無効化されること）
- Android のスクロールインジケーターの純粋な thumb 比率計算（`ScrollIndicatorGeometryTest`：`scrollIndicatorLengthFraction`／`scrollIndicatorStartFraction` の先頭・末尾・最小長クランプの不変条件、および `ScrollIndicatorState` が文書化する「未計測」センチネル `Int.MAX_VALUE`、加えて `minLengthFraction` のトラック長ガード）と composable 自体（`ScrollIndicatorOverlayTest`：スクロール開始前は非表示で開始と同時に表示されること、コンポジション途中での `ScrollableState` の差し替えにフェードエフェクトが追従すること、セマンティクスプロパティを持つノードを増やさないこと——フェード**アウト**のタイミングとタッチ入力の挙動は実機かエミュレーターでしか確認できない。下記の手動 QA 節を参照）
- AppFont（Linux の UI フォント用 Pango フォント記述のパース）
- カスタム URI スキーム登録（`UriSchemeRegistration` の OS 別ディスパッチとパッケージ版ランチャー判定、`LinuxUriSchemeRegistrar` の `.desktop` 生成——`%u` フィールドコードを含む——、`mimeapps.list` の非破壊マージ、冪等性）
- `.opml` ファイル関連付け（`LaunchArg` による OAuth URI と `.opml` パスの分類、`registerWindowsOpmlAssociation` の ProgID レジストリ書き込み、`LinuxOpmlAssociationRegistrar` の `.desktop` 生成——`%f` フィールドコードを含む——、その shared-mime-info パッケージ XML、冪等性、および `OpmlImporter` の追加/失敗件数カウントとフォルダー/タグの照合）
- FTS（FtsManager/FtsSearch、`indexMissing` の増分投入・非破壊、そのバッチの間に入る検索・書き込み・中断、`rebuildIndex` がテーブル存在を前提とすることを含む）
- Linux の SNI トレイ（`TrayPixmapTest`＝ビッグエンディアン ARGB32 / RGBA エンコーダーとアルファ保全、`TrayMenuModelTest`＝dbusmenu レイアウト、`TrayMenuRevisionTest`＝revision / `AboutToShow` / イベントディスパッチ、`DBusSignatureTest`＝export した D-Bus シグネチャ）
- Windows のトレイメニュー（`WindowsTrayMenuTest`＝構築される Swing ウィジェット・ラベル・コールバック・heavyweight ポップアップの強制。置き換え対象の AWT ウィジェットは HiDPI の Windows デスクトップで自身のラベルを重ねて描画してしまう）
- KDE Global Menu / AppMenu（`AppMenuTreeTest`＝共有メニューツリーモデルの形状／`isMacOs` による省略／有効・チェック状態のミラーリング／任意の「メニューバーを表示」項目、`AppMenuLayoutBuilderTest`＝再帰的な `com.canonical.dbusmenu` レイアウト／プロパティフィルタリング／チェックボックスマッピング／行きがけ順 id の安定性、`AppMenuRevisionTest`＝revision の増分／`AboutToShow`／クリックディスパッチ／重複排除なし、`AppMenuSignatureTest`＝`com.canonical.AppMenu.Registrar` のワイヤーシグネチャ、`MenuBarVisibilityTest`＝AWT キーコードマップ／ショートカット→ノードのマッチャ／表示状態の永続化）
- `SqliteConnectionPropertiesTest`（本番の接続プロパティが実際に全接続へ届くこと——外部キー有効化、`busy_timeout` 適用——は単発の `PRAGMA` では担保できない。JVM ドライバは複数ある接続のどれかで文を実行するため）
- `SqliteConnectionPoolTest`／`ImmediateTransactionSqliteDriverTest`（デスクトップのドライバが保持する接続。どのスレッドでも使い回すが、2 つのスレッドが同時に使うことはない（問い合わせの中の問い合わせも含む）。保持するのは最大 `MAX_IDLE_CONNECTIONS` 本。何かが失敗した接続は閉じるので、拒否された `COMMIT` がロックを残さない。別の接続による変更が見える）
- `FormatTimestampTest`（`formatTimestamp` の正確な出力を固定する。他のタイムスタンプ検証は期待値をその関数自体から導出するため、この検証はできない）
- `LazyNativePopupTest`（最初の右クリックまでネイティブなものは何も構築されない。`LocalNativeWindow` が null になる Compose UI テストでは観測できない。あわせて、クリックは呼び出し側のその後の項目ではなく、メニューを最後に表示したときの項目で解決されること）
- `WindowGeometryTest`（ダイアログウインドウのジオメトリ: オーナー中心配置と画面境界クランプ、自動フィットの計算 `fitWindowSize`/`sizeMatches`、`nextDialogFit` のドリフト補正ステートマシン——フィットが確定した**後**に Compose の関知しないところでサイズが適用される回帰ケースも依然として補正されること、拒否するウインドウマネージャがガードを無限に回さないための試行回数上限、フィットが着地するまでダイアログを不可視に保つ `presentable` フラグ——その上限を使い切った時点での解放を含め、ジオメトリを拒否するウインドウマネージャがダイアログを不可視のままにし続けることは決してない）
- マージと畳み込みの代数（`SyncAlgebraTest`。`TransportFixtures` で手作りした転送ファイルを使う）：`MergeSql` と `ReduceSql` が冪等で、3 つのファイルのどの順序でも可換で、畳み込みの畳み込みについて結合的で、畳み込んだものをマージした結果が入力を 1 つずつマージした結果と等しいこと。各フィールドグループがそれぞれの勝者に従い、同着を値で決めること。記事の本文グループが `body_updated_at` で順位を付けるので、もう一方が既読やスターをどうしていても新しい本文が勝ち、軽い行が本文を消さないこと。スターと削除が独立した 2 つのグループであること——3 台の端末での削除、それより新しいスター、さらに新しいスター解除が、どのマージ順・畳み込み順でも収束し、より新しい削除の横でスターが残ること。どちらの削除の打刻が新しくても（片方が NULL でも）最大の `deleted_cached_at` が残り、3 台の端末での削除とより後の日にフィードで見えた記録が、どの順でも記事を表示すること。`SyncMergerTest` はマージに対するローカルの書き込みを検証する: 同じミリ秒のスタンプ、マージした削除の後のスターがその削除を残したまま記事を表示すること、削除済みの行のスター解除が削除の取り消しを打刻すること、マージした削除の取り消しの後のキャッシュ削除が削除グループに勝つこと、`body_updated_at` が本文の列が変わったときだけ進む（既読・スター・削除では進まない）こと。`FeedIdentityMergeTest` は、一方の行のスターともう一方の行のキャッシュ削除がフィードの同一性の統合（同期・ローカル）を経ても残ることを、`ArticleVisibilityQueriesTest` は一覧・未読数・`aliveFlagsIn` / `idsByFeeds`・すべて既読にする、の各クエリが、スター付きの削除済み記事と、より後の日に見えたことで削除が取り消された記事を表示し、同じ日に見えただけの記事や `deleted_cached_at` のない削除の記事は表示しないことを検証する——`articles.sq` で `deleted_at IS NULL` だけの絞り込みが許可リストの外にあると失敗する検査も含む（検索は `FtsSearchTest`）。`SchemaV3MigrationTest` は `2.sqm` が `body_updated_at` を `updated_at` で初期化することを、`SyncCaptureTriggerTest` は `body_updated_at` の変更が heavy として記録されることを検証する
- クラウドデータの破損／非互換からの復旧（`SyncRepositoryTest.kt`／`SyncMergerTest.kt`：制約違反するクラウドデータ——NOT NULL 違反の NULL をクラウド DB 自身の（より緩い）スキーマだけが許していた——を、破損ファイルや外部スキーマと同様に `CloudDataIncompatibleException` として分類すること、`SyncMergerTest.mergeDoesNotClassifyABrokenLocalSchemaAsCloudDataIncompatible` がその逆（ローカル側の破損は誤分類しない）を担保すること、`SyncRepositoryTest.aFailureAfterTheMergeCommittedIsNeverBlamedOnTheCloud` がマージ commit 後の `FtsManager.indexMissing()` の失敗——壊れたクラウドスキーマと同じ曖昧な SQLite エラーコードを共有する——を誤って分類しないことを担保すること。`core/SqliteFileTest.kt`＝アップロード側と対称なダウンロードバイト列の SQLite ヘッダ検証）
- `GoogleDriveStorage.metadataListed`（`GoogleDriveStorageTest.kt`）: rev の ID で名前による検索なしに読むこと（今のバージョンを返す）、404・ゴミ箱にあるファイル・名前の変わったファイルは `null`、ID の無い rev は名前による検索、それ以外の失敗の対応付け
- `CloudStorage.serverNow`（各プロバイダーのストレージのテスト）: 応答の `Date`（同期フォルダーがまだ無い場合も）、`Date` がなければ `null`、失敗の対応付け
- `CloudStorage.reserveCreate` と、その予約のもとでの作成（`GoogleDriveReservedCreateTest.kt`。`DriveEmulator`——`GoogleDriveStorage` が使う Drive API v3 のエンドポイントを状態つきで再現し、`MockEngine` で応答するもの。各エンドポイントが従う Google の公式ドキュメントを KDoc に記す——を相手にする）: `files.generateIds` を `count=1`、`space=appDataFolder`、`type=files` で呼び、その ID を rev の `<id>:0` として返すこと。作成のメタデータがその `"id"` を含み（予約が無ければ含まない）、その ID でファイルができること。予約の `metadataListed` が作成の前は `null`（404）、後はそのファイルであること。応答が失われた作成（エミュレータが実行してから接続を切る）が、`files.list` がまだ見落としている間も予約を通して見つかり、読めること。`createReserved` が名前による検索をせずに予約のもとでファイルを作り、その予約での作成が届いた後やそのファイルが削除された後（エミュレータの、ドキュメントに書かれていない前提）は「使用済み」（Drive の 409）と答え、同じ名前の ID の小さいファイルには負けて（自分のファイルを削除し、競合）、それ以外はストレージのエラーで失敗すること。エミュレータが遅らせた作成を、その ID がそれまでに使われていなければ後で実行すること。エミュレータが app data 以外の space の `generateIds` を拒むこと。Dropbox・OneDrive・Nextcloud は何も予約せず、要求もしないこと
- Google Drive の resumable upload による作成（`GoogleDriveResumableUploadTest.kt`。`DriveEmulator` を相手にする）: 5,000,000 バイトのファイルは 1 回の要求で、1 バイト大きいものは
  セッションで、全体を、転送用の長いタイムアウトで送ること。version の無い応答では、ファイルを ID で読み直すこと。2 つの要求のどちらの失敗（容量不足、サインイン、5xx、404、308）も
  ほかと同じエラーになり、再試行しないこと。ただしレート制限では新しいセッションを始めること。セッションの URL が無い、相対、HTTPS でない、別のホストやポートのものは、何も送らずに
  拒み、エラーのメッセージに URL を出さないこと。応答が失われてもファイルが二重にならないこと。予約した ID を開始の要求で送ること。同時に作られた 2 つのうち ID の小さい方が残ること
- プロバイダごとの `CloudStorage.rename`（`DropboxStorageTest.kt`／`GoogleDriveStorageTest.kt`／`OneDriveStorageTest.kt`。退避先の衝突・退避元の不在ケースを含む）と、差分同期以前からの移行が使う退避名（UTC 整形された時刻と退避の id。同じ秒の 2 つの退避が別の名前になること、小文字の UUID でない id は拒否すること）と、退避名の形の判定（`cloudBackupForm`: この版が書く `keryx-archive-<stamp>-<id>` は `CURRENT`、以前の版の `keryx-…` は `LEGACY` で、その `-N` 付きの形も受け付ける。正しい id の無い `keryx-archive-` の名前——id 無し、`-N` 付き、大文字・短い・長い id——と、先頭のスラッシュ付きの形と、0・ゼロ埋め・桁数超過の接尾辞は拒否する。stamp は読まないので、存在しない日付も受け付ける。それ以外の名前は拒否する）の `core/CloudBackupPathTest.kt`。同じファイルで `isKeryxSyncFileName`（真になるのは転送ファイル名、どちらの形の引退マーカー、ポインタ、スタブ、どちらの形の退避にちょうど一致するときだけで、ユーザーの `ks-notes.txt` や `keryx-notes.txt`、`ks-` だけの名前、ID が UUID でないマーカーや転送ファイルの名前は偽）
- クラウド転送のファイルストリーミング（`StreamedDownloadTest.kt`：どのプロバイダーも、ダウンロードを受信しながらディスクに書くこと。`CloudFileTransferTest.kt`：レスポンスボディが複数チャンクにまたがっても宛先ファイルへそのまま書かれること、短いペイロードが既存の宛先ファイルに追記されず置き換わること、`FileUploadContent` がファイルをストリームし——Drive の `multipart/related` 封筒を可能にする prefix/suffix で包む場合も含めて——正しい `contentLength` を報告すること。`ContentDigestTest.kt`：アップロードのスキップ判定に使うチャンク単位 SHA-256——最終チャンクの変更も検出されること、ファイルが無い場合は誤一致ではなくダイジェスト無しを返すことを含む。`SqliteFileTest.kt`：パス版のヘッダ検証が、どのバッファよりも大きなファイルでも先頭16バイトだけで判定すること）
- Nextcloud プロバイダー（`data/cloud/nextcloud/`）：`NextcloudUrlTest`（アドレスの正規化を表駆動で。スキームの付加、ブラウザの URL をベースまで切り詰めること、`http://` やその他のスキームを HTTPS 必須とすること、認証情報・クエリ・フラグメント・不正なホストを拒否すること）。`NextcloudServerProbeTest`（`installed: true` の `status.php`、3xx を追わずに Nextcloud ではないとすること、応答なしを到達不能とすること）。`NextcloudStorageTest`（`MockEngine` で `CloudStorage` の全メソッド：各リクエストの Basic 認証と User-Agent、`If-Match` がそのまま渡ること、412 が競合になり、423（ロック。何も書いていない）はどの書き込みの段階でもストレージエラーになること、`create` の `MKCOL` → 一時名への `PUT` → `MOVE Overwrite: F` と、412 やアップロード失敗時に一時ファイルを消すこと、`rename` の 412 がストレージエラーになること、ETag がない場合、401 が認証エラーになること、キャンセル、アプリパスワード以外や HTTPS でない認証情報をリクエストなしで拒否すること、名前空間の接頭辞に関係なく `PROPFIND` を読めること、読めないメンバーで一覧が失敗するのはそれが Keryx の書くファイルのときだけであること——ユーザーの `ks-notes.txt` では失敗せず、本物の転送ファイルでは失敗する）。`CloudStorageResponseTest`（`headerRevOrConflictOr`）。`NextcloudLoginFlowTest`（404 → 200 のポーリング、約 1 秒ごとのポーリング、仮想時間での 20 分のタイムアウト——`MockEngine` をテストのスケジューラで動かすので、処理中のリクエストが仮想時間をタイムアウトまで飛ばすことはない——、成功・失敗・キャンセルのいずれでも `LoginPageLauncher.close()` が呼ばれること、HTTPS でないエンドポイント・ページ・許可されたサーバーの拒否、OCS からのユーザー ID の取得と、完了できなかったアプリパスワードの失効）。`NextcloudServerControllerTest`。そして登録まわりの `CloudSessionTest`（Static の revoke が `DELETE core/apppassword` を呼ぶこと、`serverUrlOf`）、`CloudSyncControllerTest`/`SetupControllerTest`（`CloudConnectRequest` がフローに届くこと、`reconnectServerUrl`）、`CloudStorageAvailabilityTest`（Nextcloud が最後に並び、キーなしで提供されること）、`TokenBackupExclusionTest`、`CloudProviderRowTest`/`NextcloudServerDialogContentTest`、`StringCatalogParityTest`（`InfoPlist.xcstrings`）、`KeryxSdkTest`（`openLoginPage`/`closeLoginPage`、`newNextcloudServerController`）
- 差分同期（`SyncRepositoryTest.kt`。`SyncTestSupport.kt` の `FakeCloudStorage`——遅れる一覧、名前の重複、削除済み
  ファイルが出続ける一覧、存在しないファイルへの 404、create-only とリビジョンチェック付きの書き込み——と、端末ごとに
  ファイル DB とリポジトリを持つ `SyncDevice` を使う。[sync-architecture.ja.md](sync-architecture.ja.md) の「同期フロー」参照）:
  - 各手順: 最初の端末がポインタを作る前にベースをアップロードすること、何もすることのない同期がペイロードを
    運ばないこと（ポインタと `keryx.db.gz` の `metadata` 2 回）、ローカルの変更が次の差分として送られ outbox の記録が消えること、差分の送信中の
    書き込みが次の差分に入ること、参加する端末がクラウドをマージしてクラウドに無い行だけを送ること（新しいものが
    無ければ何も送らない）、世代の変化で端末が再参加すること。
  - 分類: 壊れたポインタ、壊れた・ハッシュの合わない・型の誤った差分が `CloudDataIncompatibleException` になり、
    その同期では何もマージされないこと（壊れたファイルは先に 2 回ダウンロードする）、新しい形式のポインタや差分が
    カーソルを進めずに `SchemaVersionException` になること、一時的なダウンロード失敗が次の同期で再試行されること、
    マージのコミット後の失敗をクラウドのせいにしないこと。
  - 受信: 差分が一度だけマージ・記録されること（二度とダウンロードしない）、一覧の隙間でカーソルが止まっても後の
    差分はマージされること、重複した名前を一度だけ取得すること、一覧にあってダウンロード時に消えていたファイルを
    まだ一覧に無いものとして扱うこと、他人のファイルを無視すること、マージした記事の `search_text` と索引、リスナー
    への通知。
  - 不要になった outbox のエントリ（`OutboxPruneTest.kt`）: 受信のマージ後、行がクラウドの行と等しくなったエントリは
    削除され、なお勝つものは残って送られること。対象は既読状態、設定、フィードのタイトル、フィードとタグのリンク、
    タグの名前・色、フォルダ名、フィードのフォルダ移動（raw の割り当て）、同じ URL の 2 つのフィードが正規の id へ
    畳み込まれる場合（フィードの行とリンクは削除され、同一性の辺は残る）。新着記事は、クラウドが本文を持っていれば
    light で、本文の stamp が勝てば内容つきの heavy で送られること。マージと送信の間の書き込みが送られること。
    差分同期以前のファイルをレガシー監視が取り込んでも何も取り除かないこと。プラットフォームのスモークテストは、
    heavy の記事エントリを light にする文とフィードの raw のフォルダ割り当てとの結合を含め、全テーブルの取り除きの文を `DatabaseMerger.mergeTransport` 経由で
    システム／同梱の SQLite 上で実行する（`AppleDatabaseTest`、`DatabaseMergerDeviceTest`）。どれも 1 つの共有フィクスチャ
    （`testing/src/sharedFixture` の `OutboxPruneFixture`）を使い、desktop でも同じものを実行する。
  - 送信の各手順での中断（テストのフックが例外を投げ、同じ DB の上でリポジトリを作り直す）: アップロード前（同じ名前で
    再開）、アップロード後（再開時に確定し、2 つ目のファイルを作らない）、確定後（残った保存ファイルを片付け、何も
    送り直さない）、壊れた保存ファイル（新しい ID になり、変更を送り直す）、失敗したアップロード（試行を残す）。
  - 複製: 元の端末の新しい差分を見た復元コピーが、送信の前に再参加すること。互いに見えないまま同じ `seq` を書いた
    2 つのコピーが、どちらも再参加し何も失わないこと。
  - 畳み込みとガベージコレクション: 畳み込みが最初のベースを支配して置き換え、覆われた差分は猶予期間より古く
    なってから消え、新しい端末が残ったものから収束すること。ベースがベクトルの含意しないものだけを列挙すること。
    回線が許さない間は畳み込まないこと。猶予期間より長く離れていた端末が、隙間を残さなかった差分のためにベースを
    取得すること。支配するベースを確認できない間は支配されたベースを残すこと。同時に畳み込む 2 台（片方の畳み込みの
    中で強制する）が互いのベースを消さずに収束すること。
  - 古い世代と退避ファイル（純粋な規則は `StaleCloudFilesTest` — マーカーの名前、一覧に世代のマーカーが見えるか
    （`isRetiredIn`: 以前のビルドのものも含めどの形でも、経過時間に関係なく見え、別の世代のマーカーでは見えない）、以前の
    ビルドのマーカーはその形式のファイル（ハッシュが 12 桁）だけを消してよくし、形式 4 のファイルと `generationMayGo` は
    このビルドの形（`-v4`）のマーカーを待つこと、サーバー側の経過時間による削除対象の
    選別、世代のマーカーのうち最も新しいものが決めること（古いマーカーと並んだリセットの `ks-<old>-<new>-v4-retired.json`、
    経過時間が分からないマーカーがあればその世代を残すこと）、経過時間が不明な転送ファイルは世代のマーカーで削除されるが、
    経過時間が不明な退避は残ること、引退した世代はこの同期が読んだポインタが 30 日経つのも待つこと（1 ミリ秒足りなければ
    残り、ポインタの経過時間が——Drive が並べたどのエントリのものでも——分からないとき、ポインタが別のリビジョンで
    見えるか見えないとき、ポインタのリビジョンを持っていないときも残る）、退避はポインタに関係なくそれ自身の経過時間で
    消えること（より若い退避や経過時間の分からない退避と名前が同じ退避は残り、同じ名前の古い退避 2 つは 1 回だけ消す）、
    1 回 50 件の上限と、前の同期が最後に試した名前の後ろから続けて先頭に戻ること（名前の前・間・後ろ、もう候補に無い
    名前、記録が無い場合）。`ageByServerClock` は
    `AgeByServerClockTest` と各プロバイダーの `*StorageTest` — 一覧のページの `Date` からファイルのサーバー側の更新時刻を
    引いた値になり、どちらかが無いか読めなければ `null`。Drive の `fields` と Nextcloud の PROPFIND の本文がその時刻を
    求めること。`SyncDevice` を通したものは `StaleGenerationRetirementSyncTest`・`StaleCloudFilesGuardsSyncTest`・`StaleCloudFilesCapSyncTest`・`RetiredGenerationRepairSyncTest`（共通部分は `StaleCloudFilesSyncTestBase`）で、サーバーの時計は `FakeCloudStorage.serverClock`）:
    リセットで `ks-<old>-<new>-v4-retired.json` が置かれ、引退した世代はマーカーから、`keryx-archive-…` の退避は
    書かれてから、サーバーの時計でちょうど 30 日で削除され、その 1 ミリ秒前には削除されない。端末の時計だけが進んでも
    何も削除されない。作成中の世代は削除されない — リセットしている端末とは**別の端末**が、リセットの途中（リセットする
    端末の `AFTER_SEND_UPLOAD` から強制）に自分の時計を 60 日進めてその世代を一覧に見ても、削除されない。マーカーの無い
    世代（前の版のリセットが残したもの）と、前の形の `keryx-…` の退避は何年経っても残り、id の無い `keryx-archive-` の名前も残る。別の端末による古い退避の
    削除の途中（`BEFORE_STALE_DELETE` から強制し、古い退避はフェイクからすでに消えている）に、ちょうどその秒を時計が指す
    端末が作った退避は、古い退避と別の名前になり、残る。現在の世代、ポインタ、スタブ、
    マーカー、関係のない名前は削除されない。マーカーを残したまま現在の世代に戻った世代（フェイク上でポインタを書き換える）が
    後のリセット——同期すればその世代を同期自身が置き換えるので、同期の前に行う——で置き換えられたら、そのリセットから 30 日残る——そのリセット自身のマーカーがずっと届かない場合
    （`BEFORE_RETIRED_MARKER` で書き込みを失敗させ、リセットした端末はその後同期しない）も、別の端末はリセットのポインタの
    書き込みからちょうど 30 日まで世代を残し、そのとき削除する。リセットのポインタの書き込みとマーカーの間に別の端末が
    同期した場合（`BEFORE_RETIRED_MARKER` の中で強制）も残す。どちらも一覧に見えるマーカーは 30 日を過ぎたものだけである。
    ポインタが消えたとき、別の端末のリセットで自分の世代が引退している端末は、その世代を指し直さずに置き換えて
    負けた世代の印を付け、もう一方の端末が再参加してリセット後の変更が届く。リセットのマーカーまで消えた場合（ポインタと
    マーカーの両方がアプリの外で削除され、その世代が引退していることを示すものがクラウドに残らない）も同じである。リセットが置き損ねたマーカー（`BEFORE_RETIRED_MARKER`
    で失敗させたもの、そこでのクラッシュと `restart()`、または一時ファイルの書き込みのローカルな I/O 失敗——これはリセットを
    失敗させず、差分同期以前のファイルの置き換えも飛ばさない）は `ks_retire_confirmed` に残って次の同期で置かれる。ポインタの
    書き込みが conflict 以外で失敗したリセットの記録は、そのときポインタが別の世代を指していればマーカーを置かずに消える。
    確定した引退は、同期を挟まずに行った 2 回目のリセットでも失われず、次の同期で両方のマーカーが置かれる——1 回目の
    書き込みが届いたのに応答が失われた（`BEFORE_POINTER_REPLACE` からポインタを書き換え、アップロードを失敗させる）場合も、
    その世代を置き換える 2 回目のリセットが確定させる。接続解除で `ks_retire_confirmed` は消え、壊れたものは捨てられる。
    読めないポインタに対するリセットは、書き込みに勝ったら自分の世代に自分のマーカーを置き——ポインタに指されたと分かっているか
    どうかにかかわらない（ポインタの作成の応答を失った最初の端末、`queueCreateLostResponse`。ポインタのダウンロードは
    `queueDownload` で失敗させる）——、その世代のファイルは 30 日後に消える。同じリセットのベースのアップロードがその後
    競合でなく失敗する（`BEFORE_SEND_UPLOAD` から `queueCreate`）と、何にも印を付けず負けた世代も記録しないので、別の端末が
    参加したポインタの世代を、その端末の次の同期が修復することはない。別の世代を指す（フィールドの無い）ポインタに対する
    リセットは、まず自分の世代から受信し——そこにいてもう同期しない端末の変更が、後から参加する端末に届く——、その世代に
    負けた世代として印を付け、そのファイルを消してよくなるまで離れた後の受信を続け、その後ファイルは消える。同じリセットで
    自分の世代からの受信が失敗すると（`downloadHook` から `queueDownload` で HTTP 503）、リセットはその失敗で終わり、端末は
    自分の世代に残り、ポインタは変わらず、印も負けた世代の記録も、離れた後の受信の記録も残らず、次のリセットは変更を
    受信して成功する。ポインタが見つからないリセットは、リセットの世代を指す
    ポインタを次の同期が読んで初めてその世代に印を付け、作成が勝ったように見えただけのもの（`queueCreateOf`。両方の検索が
    ポインタを見落とす）は何にも印を付けず、どのポインタにも指されたことのない世代にいるものはその世代に負けた世代として
    印を付ける。`files.list` がポインタを見落とす間の Google Drive でのリセット（`GoogleDriveRevisionCheckedWriteSyncTest`、
    `DriveEmulator`）は、ポインタをその場で置き換え、置き換えた世代に印を付ける。ID の大きい重複ポインタは、両方が一覧に
    見えた同期が削除し、次の同期で古いファイルの削除が進む（同じテスト。`DriveEmulator.listingDate` で一覧のどのファイルにも
    経過時間を持たせる。ストレージが ID の最も小さいものを残すことは `GoogleDriveDeleteDuplicatesTest`）。別の端末のリセット
    （途中に強制）にポインタの書き込みで負けたリセットは自分の作った世代にマーカーを置いて勝った側の世代に参加し
    （勝った側の `"replaced"` は別の世代を指すので、まずその世代から受信する。そのためファイルは猶予期間の同期 1 回後に消える）、
    ポインタ作成の競争に負けた最初の端末は自分の世代にマーカーを置く。どちらも 30 日後に削除される。その両方の経路で、
    マーカーの書き込みが失敗すると（`queueCreate` で注入）世代は `ks_retire_lost` に残り、後の同期で置かれる——マーカーが無いのに
    `create` が conflict を返した場合も、リセットのマーカーでも負けた世代のマーカーでも同じく残り、マーカーがすでにあっての conflict は
    置けたとみなす。記録が
    ある間は、ポインタが消えても最初の端末は負けた世代を指し直さない——マーカーが置けたがまだ一覧に見えない（`listingDelay`）とき、
    ポインタの作成が通ってしまう（Drive の重複ポインタ。`StaleCloudFilesGuardsSyncTest` のポインタが 2 つの場合も）ときも同じで、
    代わりに新しい世代を作り（同じ名前でマーカーをもう一度試すので、2 つ目のマーカーは置かない）、記録はその世代を離れた後の同期まで残り、
    新しく作った世代も、別の端末の作られたポインタのために、今度は負けた世代として離れる。ベースの後（`AFTER_SEND_COMMIT` からのクラッシュ）や
    その途中（`AFTER_SEND_UPLOAD` から）で止まり、別の端末のポインタを見つけた最初の端末は、そちらに参加するときに自分の
    世代に印を付ける。何も送っていない世代にも、そのポインタが無い所に作られたものなら負けた世代の印を同じように付け（ファイルの
    無い世代のマーカーで、害は無い）、`"replaced"` が別の世代を指すリセットのポインタでも同じく付ける。ポインタに指された世代（別の端末のリセットで置き換えられたもの）には
    固定形のマーカーを置かない。接続解除で記録は消え、壊れた記録は捨てられる。
    引退した世代を指すポインタは次の同期で置き換えられる（`RetiredGenerationRepairSyncTest`）: 報告された場合——その世代の
    ファイルが削除され、その世代を指すポインタが作り直される——では、その世代に残っていた端末が全量送信とともに再参加し、
    もう一方の端末が受け取っていなかった変更が届き、それ以上の置き換えは起きない。一覧の遅れでベースが見えないだけの、
    マーカーの無い世代では修復しない。修復はまず引退した世代から受信する——二度と同期しない端末の変更が新しい世代に届き、
    ポインタは `"replaced":null` を持ち、マーカーは置かれず、保留の記録も残らず、その世代は離れた後の受信のために
    記録されて、受信マーカーで引退する。1 回の同期でポインタが 2 度無いように見えた（`metadataHook` が無いという検索結果を 2 回並べ、最初に離れる
    ときの `BEFORE_LEAVING_JOIN` の中でほかの端末の変更を強制する）ためだけに負けた世代として記録された健全な世代でも、その変更は修復の
    受信が引き継ぎ、修復は受信したうえで離れたその世代に引退マーカーを置かない: それは `ks_retire_after_receive` で待ち、
    次の同期が置く、修復の世代を指す受信マーカーがそれを引退させ、待たせていた記録をすべて片付ける。使えないデータのある世代の修復も、リセットを勧めずにそれでも世代を
    置き換え、受け取れなかったものは離れた後の受信で届く。受信のダウンロードが失敗する修復は同期を失敗にし、次の同期が
    そのファイルを受信して修復する（`RefusedDownloadSyncTest`: 1 日拒まれ続けたファイルは、離れる・修復する・リセットする
    世代も、すでに離れた世代のほかのファイルも、もう引き止めない）。転送スキーマの新しい delta のある世代の修復は、代わりに
    `SchemaVersionException` で同期を失敗にし、何も書かず、端末はその世代に残る。修復自身の確認の後で回線が従量制に変わる
    （`FakeCloudStorage.listHook`）と、受信はベースのダウンロードの前で止まり、何も書かず、ポインタも端末の世代も
    変わらない。2 台が同時に修復すると（片方の同期全体をもう片方の `BEFORE_POINTER_REPLACE` の中で
    強制）勝者 1 台に落ち着き、負けた端末は自分の世代に印を付け、保留の記録を残さない（負けた世代は、勝者の世代での次の同期まで
    `ks_retire_lost` に残る）。Google Drive で 2 台が同時に修復し、両方のポインタの書き込みが通る（後の書き込みが先の書き込みを
    気付かれずに上書きする。`FakeCloudStorage.skipNextRevisionCheck`。先の修復、その世代への参加、そこへの変更の送信は同じ
    フックから強制する）と、後のポインタは置き換えた世代を示さないので、先に修復した端末は自分の世代から変更を
    受信してから移り、受信マーカーで引退させ、送った端末が二度と同期しなくても、後から参加する端末に変更が届く。もう一度作り直されたポインタは
    再び修復される。従量制回線の自動同期は修復の前で止まってクラウドを変えず（そこでの次の自動同期は一覧すら取らない）、
    制限が無くなれば修復する。`ks_retire_lost` だけで引退が分かる世代も修復される。同じ同期がマーカーを置き、
    それがその同期の一覧に見えない（`listingDelay`）失われた世代は、ポインタがそれを指す間 `ks_retire_lost` に残るので、
    再参加ではなく修復され、その次の同期で記録から外れる。一覧に見えるマーカーが 30 日をとうに過ぎた古い
    ものだけでも（修復はマーカーを置かない）、置き換えた世代は修復のポインタの書き込みからちょうど 30 日まで残る
    （消してよくなった同期で端末のそこからの受信が終わり、その次の同期が消す）。
    競合以外で修復のポインタの書き込みが失敗すると同期は失敗し、次の同期が保留の記録を消して再び修復する。1 回の同期で削除する
    のは 50 件までで、次の同期は最後に試した名前の後ろから続けるので、順番の先頭で削除が失敗し続ける名前があっても、残りは
    削除される。サーバー側の経過時間をまったく伝えない一覧（マーカーのも退避のも分からない）では何も削除されない。引き継いだ防御とコスト: 同期中にポインタの
    リビジョンが変わったとき、ポインタの再読み込みが失敗したりポインタが消えていたりしたとき（`metadataHook` で強制。
    書き換えのあとは、引退した世代はそこから 30 日待つ）、
    畳み込みが許されないとき、ベースのダウンロード前や全量送信の前にネットワークの都合で止まった同期、最後まで進まずに
    失敗した同期では何も削除しない。削除の失敗で同期は失敗しない。削除するものがなければリクエストは増えず、あれば
    ポインタの読み込みが 1 回増える。削除済みの世代に残っていた端末が、送っていない変更ごと再参加し、何も失われない。
    リセットしていない端末も削除し、同じファイルを 2 台が削除しても（片方の削除の途中にもう片方を強制）どちらも成功する。
    削除後もまだ一覧に出るファイルは再び削除される。2 つ目の削除でキャンセルされた同期は残りを次の同期に任せる。
    ポインタが無いとき、自分の世代を持つ端末は、それを指さずに置き換える（`PointerAbsentReplacementSyncTest`）:
    健全な世代からポインタだけが削除された場合——世代は置き換えられて負けた世代の印が付き、もう一方の端末は送っていなかった変更を
    持って再参加し、すべてが揃い、その後は静か。離れる世代にしかない変更（それを送った端末はデルタを送った後二度と
    同期しない）は置き換えの前に受信され、置き換えた端末にあり、30 日後に離れた世代のファイルが削除された後も、
    新しい世代に参加する端末に届く。ベースすべてと最後の 1 つ手前の差分が消えた世代も、欠番の先まで受信して置き換える。
    そこからの受信が失敗すると（ダウンロードのエラーをキューで与える）同期は失敗し、クラウドには何も書かず、端末は
    自分の世代に残り何も記録せず、次の同期が受信して置き換える。代わりに使えない差分（gzip でない）を置くと受信は
    打ち切られ、それでも世代を離れる——受信マーカーで引退させて置き換え、クラウドのデータのリセットは案内されず、自動同期も止まらない——。
    以前の同期でそこからマージしたものは残り、打ち切った受信が取得したもの（ほかの端末の後の変更）は、代わりに同じ同期の
    離れた後の受信が、使えない差分より前に取得してマージする。その端末も
    作られたポインタのために同じように離れ、自分の変更を持ってくる。使えない差分より名前順で後ろにある正しい差分は、打ち切った
    受信が片付けていないので受信済みとは記録されず、離れた端末の次の「離れた後の受信」で取り込まれ、すべての端末に届く。置き換えの
    全量送信が失敗する（`BEFORE_SEND_UPLOAD` から `queueCreate`）と、受信マーカーは送信を待つのでマーカーも受信マーカーも
    置かれず、離れた世代は `ks_retire_lost` に残り、次の同期が新しい世代を作って送信の後で受信マーカーを置く。作られたポインタの
    ために、ほかの端末の変更を受信したうえで自分の世代を離れた端末が、全量送信のアップロードの直前（`BEFORE_SEND_UPLOAD`）で
    止まると、離れた世代のマーカーも受信マーカーもどの形でも無い。再起動の後の次の同期のステップ 1 も送信の前には置かず、
    送信がその変更を運んでから、現在の世代を示す受信マーカーを置き、負けた世代の記録も外れる。同じ端末の `BEFORE_SEND_UPLOAD`
    の中でほかの端末のリセットを強制し、その送信がリセットの捨てる世代へ行くと、離れた世代には引退マーカーも数えられる受信
    マーカーも付かず、猶予期間が過ぎても消してよくならず、リセットの世代に参加する端末がそれを孤立した世代として引き受けて、
    そこから変更を受信する。ベースのアップロード（`AFTER_SEND_UPLOAD`）や確定（`AFTER_SEND_COMMIT`）の
    後で止まった最初の端末は新しい世代を作って中断した世代を受信マーカーで引退させ、2 台目がそこに参加する。2 台が同時に置き換えると
    （片方の同期全体をもう片方の `BEFORE_POINTER_CREATE` の中で強制）勝者 1 台に落ち着き、離れた世代は受信マーカーで引退し、
    負けた端末が作った世代には負けた世代の印が付き（離れた後は受信マーカーでも引退し）、保留の記録は残らない。従量制回線の自動同期は置き換えの前で止まり、クラウドも端末の世代も変えず、制限が
    無くなれば置き換える。名前による検索が一度ポインタを見落としても（`metadata` の答えをキューで与える。Google Drive の
    遅れ）、既知のリビジョンを通して読み（`metadataListed`）、置き換えずにいつもどおり受信する。その間に別の端末の
    リセットで書き換えられていれば、読んでその世代に参加する。その確認が失敗すると（`queueMetadataListed`）、同期は
    失敗し、何もアップロードせず、世代も変わらない。自分の世代に何も送っていない端末（参加のベースのダウンロード中に回線が
    従量制に変わり、全量送信が延期された）も、置き換える前にそこからほかの端末の最後の変更を受信し、印を付け、
    `"created":true` の付いたポインタを作り、その変更は後から参加する端末に届く。作られたポインタのために離れる場合:
    オフラインの間にリセットを逃した端末が、ポインタとリセットのマーカーが削除されているのを見て古い世代を置き換える。
    3 台目が変更を送って止まったリセットの世代にいる端末は、再参加の前にその変更を受信し、リセットの世代に負けた世代の印を
    付け、すべての端末——後から参加する端末も——がそれを持ち、30 日後にリセットの世代のファイルが削除された後も残る。
    `"created"` の付かないリセットのポインタには、置き換えられた世代から受信せずに参加し、リセットのマーカーだけが残る。
    作られたポインタの経路で、受信が失敗すると（離れる世代の最初のファイルで `downloadHook` からダウンロードのエラーを
    キューで与える）同期は失敗し、何も書かず何も記録せず、次の同期が受信して再参加する。離れる世代に使えない差分が
    あると、受信は打ち切られ、端末はその世代に印を付けてリセットを案内されずに再参加し、その受信がマージするはずだった
    変更は、同じ同期の離れた後の受信が使えない差分より前に取得してマージし、使えない差分より名前順で後ろにある正しい差分は次の同期で取り込まれる。従量制回線の自動同期は受信の前で
    止まり、クラウドも端末も変えない。離れる世代を記録した後、参加の前で止まると（`BEFORE_LEAVING_JOIN` からの
    クラッシュ）、次の同期がもう一度受信して再参加する。結果の分からないポインタの作成（`ks_pointer_pending`。
    `FakeCloudStorage.reservesCreates` で Google Drive と同じように予約する）: 最初の端末の作成が届いたのに応答が失われ
    （`queueCreateLostResponse`）、2 台目がそこに参加して送信し、その後で名前による検索が一度それを見落としても、予約を
    通して見つかり、最初の端末は印を付けずに自分の世代に残って変更を受信し、2 台目もそこで続ける。クラウドに届かなかった
    作成（`queueCreateOf`）は予約を通して見つからず（404）、その予約で送り直され（`createReserved`）、端末の世代のポインタが
    作られて、端末はその世代に残る。その確認の後でサーバーが実行する作成（`queueCreateDelayed`、`landDelayedCreates` で
    実行）も同じように確定し、遅れた要求は何も作らず、2 台目が参加し、後で置き換えは起きない。送り直す直前に遅れた要求が
    届くと（`createReservedHook`）、予約が使用済みと分かり、予約を通してポインタを読む。作られた後でアプリの外で削除された
    ポインタは、送り直すと使用済みで、やはり無く、置き換えられる。送り直しが失敗すると（`queueCreateReserved`）同期は失敗し、
    何も書かず記録を残し、次の同期が確定させる。リセットの保留中の作成は `"created"` なしで、同じ `"replaced"`（予約と一緒に
    `ks_pointer_pending` に記録したもの）を付けて送り直され、別の端末は自分の世代に印を付けずに参加する。世代に
    いたことのない端末が、ポインタが無いときにリセットすると、`"replaced":null` を `null` として記録し、そのまま送り直す。
    読めない記録（以前の 2 フィールドの形式、`0`/`1` 以外の `created` フィールド、世代 id でない `replaced` フィールド、
    区切りが無いもの）は捨てられ、それで送り直すことはなく、同期は最初の端末としてポインタを作る。名前による検索が見落としていたほかの端末のポインタに送り直しが負けると、記録を消して
    勝った端末の世代に参加する。予約の確認が失敗すると
    （`queueMetadataListed`）同期は失敗し、何もアップロードしない。ポインタが無いときのリセットで作成の応答が失われ、
    別の端末が参加した場合も、同じように世代に残る。作成が競合すると（もう一方の同期全体を `BEFORE_POINTER_CREATE` の
    中で強制）、再試行の前に予約が消える。予約が失敗すると（`queueReserve`）、ポインタを作ろうとする前に同期が失敗する。
    同じ 2 つの場合を Google Drive で端から端まで（`GoogleDrivePointerCreationSyncTest`: 本物の `GoogleDriveStorage` を
    通した 2 台の端末と `DriveEmulator`。その `files.list` はポインタを一度隠す）: 応答の失われた作成が予約した ID で
    見つかり、端末は印を付けずに世代に残ること。Drive に届く前に切れた作成が、その ID で送り直されて残ること。その ID での
    問い合わせの後で Drive が実行する作成（`DriveEmulator.delayCreate`、`landDelayedCreates`）が送り直しで確定し、遅れた
    要求には 409 が返って 2 つ目のポインタができないこと。作られた後で削除されたポインタが、送り直すと 409 になり、置き換え
    られること。
    消えていた差分が、一覧が隠していた欠番を残すと（`SyncRepositoryTest`: 削除されたのに `ghostListings` で一覧に残り、
    端末が一度も見ていないベースだけがカバーする）、そのベースを同じ受信の中で取得し、その変更は 1 回の同期で届く。
    離れようとしている世代に、離れる前の受信の後で届き（`BEFORE_LEAVING_JOIN` で強制）、離れた後の受信でのダウンロードが
    失敗し、その後で消された差分は、その世代のファイルがその端末の受信マーカーを待ってまだ消してよくなくても、次の同期が
    問い合わせる: 消えたと分かると受信済みと記録され、受信マーカーがその世代を引退させ、記録は猶予期間が過ぎて初めて終わる
    （`TrailingReceiveSyncTest`）。引き受けた孤立した世代のファイルで、ダウンロードが失敗し、その後で消されたものも同じである
    （`OrphanedGenerationSyncTest`）: そのファイルを消してよくするマーカーはなく、受信マーカーを置くのはこの端末だけだが、次の
    同期が消えたと分かって受信済みと記録し、受信マーカーを置き、記録は残る。離れる前の受信は網羅的である（`TrailingReceiveSyncTest`）: 最近受信した端末が自分の世代を離れるとき、一度も見ていない
    ベースだけがカバーする差分（ベースの `ks_covered` に名前がある）が消えたのに一覧に残っていても（`ghostListings`）、離れる
    前にそのベースを取りに行って受信済みと記録し、その変更は新しい世代に参加する端末に届く。離れた後の受信が、正常な差分
    2 件の後で使えない差分（gzip でなく、端末 ID が名前順で最後に来るもの）に当たると、正常な 2 件をマージし、3 件とも
    受信済みと記録し、リセットは案内せず、正常な変更は後から参加する端末にも届く。最初に当たったときは、そのファイルだけを
    記録し、その後ろの正常な差分は次の同期に任せる。使えないファイルより前に取得した分のマージも使えないとして失敗すると
    （検証を通ったファイルはきれいにマージできるので、使えないファイルのダウンロード中に `downloadHook` から離れた後の受信の
    畳み込み用ファイルを上書きして起こす）、その受信で取得したファイルはすべて受信済みと記録され、何もマージされず、同期は
    成功する。
    置き換えた世代を示すリセットのポインタ（`ReplacedPointerSyncTest`）: リビジョンチェック付きの書き込みが、
    その間に削除されたポインタを作ってしまうリセット（`FakeCloudStorage.revisionCheckedUploadCreatesMissing`。OneDrive が
    断ることを文書化していない挙動）で、その間に別の端末がポインタが無いのを見て世代を作り、3 台目の端末がそこに参加して
    変更を送る——どれもリセットする端末の `BEFORE_POINTER_REPLACE` から強制する——と、その世代の端末は離れる前にその変更を
    受信して印を付け、送った端末が二度と同期しなくても、後から参加する端末に届くこと。2 台が同時にリセットし、後の書き込みが
    先の書き込みを気付かれずに上書きする（`FakeCloudStorage.skipNextRevisionCheck`。Google Drive の原子的でない確認。先の
    リセット、参加、変更は同じフックから強制する）と、上書きされたリセットの世代の端末はそこから受信して印を付け、変更が後から
    参加する端末に届き、すべての端末がそろうこと。ポインタが置き換えた世代として示す世代にいる端末は受信せずに参加し、
    リセットのマーカーだけが残ること。`"replaced"` の無い以前のビルドのリセットのポインタを読む端末も同じであること。
    読めないポインタに対するリセットは `"replaced":null` を書き、別の端末は再参加の前に自分の世代から受信して印を付けること。
    その世代のほかの端末がもう同期しなくても、リセットする端末自身がまず自分の世代から受信すること——その後同期しない端末の
    変更がリセットのベースに入って後から参加する端末に届き、その世代は離れた後の受信の対象として記録され、負けた世代としては
    記録されず、リセットのマーカーだけが付くこと。
    2 回のリセットを逃した端末は、ベースと 1 つの差分が消えた自分の世代から受信し、その世代にもう一度印を付けること。
    ポインタが見つからないリセット（`PointerAbsentReplacementSyncTest`）は、自分の世代を `"replaced"` に示すポインタを作ること:
    リセットした端末が見ていない世代——ポインタが無い間に別の端末が作り、3 台目が参加して変更を送り、同期をやめた世代——に
    いる端末は、離れる前にその変更を受信して自分の世代に印を付け、変更は後から参加する端末に届くこと。リセットした端末自身の
    世代にいる端末は受信せずに離れ、リセットのマーカーだけが残ること。
  - リセット（すべての端末が再参加する新しい世代になり、古い世代は退避として残る。別の端末のリセットに負けたら
    その世代に参加する。使えないデータから回復すると自動同期が再開する）と接続解除（記録を止め、接続の管理情報と
    保存中の送信を消し、`ks_search_pending` は残し、実行中の同期——成功でも失敗でも——に取り消されず、再接続は
    ローカルのみの間に書いたものを持って新たに参加すること）。
- 差分同期以前の形式からの移行とレガシー監視（`LegacyMigrationTest.kt`。同じ `FakeCloudStorage` と `SyncDevice` を使い、
  バージョン 2 の DB とスタブは `SyncTestSupport.kt` の `PreDeltaFiles` で作る。[sync-architecture.ja.md](sync-architecture.ja.md)
  の「差分同期以前の形式からの移行」参照）: `keryx.db.gz` だけがあるクラウドを端末が移行すること（すべての行が
  `search_text` ごとマージされ、最初のベースが差分同期以前の行と端末自身の行を持ち、ベース・ポインタ・ダウンロードした
  バイトそのままの `.bak`・スタブの順に書かれ、スタブのリビジョンが記録され、次の同期は `metadata` 2 回だけで、2 台目は
  参加してスタブを記録するだけであること）。最初の端末がマージとポインタの間にいる間に別の端末が移行を最後まで行い
  ポインタを作った場合（通常の参加になり、退避は 1 つ）。別の端末が先にスタブを置いた場合（記録し、そのまま残す）。
  スタブで置き換える直前に古いビルドが完全な DB を書いた場合（記録を有効にしたままマージするので、その行は次の差分で
  出て 2 台目に届き、退避はしない）。スタブの置き換えがリビジョンチェックに負け続けた場合（`SYNC_MAX_RETRY` 回で
  一時的な失敗になり、次の同期が仕上げる）。各手順——マージの後、ベースのアップロードと確定の前後、ポインタの後、
  退避の前、スタブの前後——でのクラッシュが、次の同期で収束し、その後の同期が静かで、ポインタの世代以外の世代には
  すべて印が付くこと（ベースがクラウドに届いた後、ポインタの前でのクラッシュは、その世代を置き換えさせる）。ベースの確定の
  後、ポインタの前で止まった移行は、その世代を置き換えたうえで、差分同期以前のファイルの退避とスタブ化も行うこと。スタブの上に
  書かれた完全な DB（Google Drive の場合）をレガシー監視が取り込み、スタブを戻し、行がもう 1 台に届くこと。ポインタの
  無いスタブを最初の端末のクラウドとして扱うこと。壊れた・型の誤った・参照の閉じていない差分同期以前のファイルが
  `CloudDataIncompatibleException` に（壊れたものは 2 回ダウンロードしてから）、新しい `user_version` のもの——テーブルを
  含む 1000 も——が `SchemaVersionException` になり、いずれも何もマージも書き込みもしないこと。古いビルドが実行する
  差分同期以前の `DatabaseMerger.merge` が、ローカル DB を 1 バイトも変えずに `SchemaVersionException` でスタブを拒むこと。
  リセットの差分同期以前のファイルの手順（「クラウドデータのリセット（退避）」参照）: スタブの上に書かれた壊れた
  `keryx.db.gz` がリセットまですべての同期を止め、リセット後はどの端末でも同期でき、`.bak` が壊れたファイルの生の
  バイト列を持ち、スタブが戻ってそのリビジョンが記録されること。検証に通らない完全な DB が同じく退避され、マージは
  されないこと。有効なスタブはそのまま残ること（それを見ていなかった端末が記録し、何も書かず退避もしない）。
  `keryx.db.gz` が無ければ無いままであること。スタブのリビジョンチェック付きアップロードの前にファイルが変わった場合
  （もう一度退避してから置き換える）と、毎回変わる場合（`SYNC_MAX_RETRY` 回で一時的な失敗になり、ファイルは書かれた
  ままで、次のリセットが仕上げる）。ダウンロードの失敗が、ファイルを置き換えずにリセットを失敗させること。退避の前、
  スタブのアップロードの前後でのクラッシュが、次のリセットまたは同期で収束すること。大きすぎてダウンロードできない
  ファイルを改名した直後にクラッシュまたは失敗したリセット: 次の同期が成功し、その間に旧ビルドがそこに書いた内容をマージ
  すること。もう一度リセットすると、その内容はマージされずに退避されること。改名したファイルは残ること。
- 分割したファイルと記事の本文。いずれも小さい上限を注入し（`SendLimits`）、中断はフック（`SyncHookPoint`）で起こす:
  - 送信（`SplitSendSyncTest`）: 収まるなら差分は 1 つ、そうでなければ上限内の複数になること。本文が、それを名指す行より後に送られることは
    ないこと。差分に収まらない本文は先に本文ファイルに入ること。ファイルの間や本文の途中で止まった送信・アップロードが、送ったものを送り直さずに
    続きから進むこと。まもなく消えうる本文ファイルに頼らないこと。参加がクラウドに足りないものだけを送ること。何も書かれずに返った
    競合を送信済みとみなさないこと（ここでは本文ファイル、`FirstBaseSyncTest` では区分）。`LargeBodySyncTest`: 送信のために数 MiB の本文を
    読むすべての経路を、2 MiB を超える行を拒む Android の `CursorWindow` の代役を通して確かめること、読む間に編集された本文。
    `BodyUploaderPackingTest`: 文章の圧縮率にかかわらず、本文ファイルが十分に埋まること。
  - 世代の最初のベース（`FirstBaseSyncTest`）: 目録が最後であること、行だけで 1 ファイルを超える場合、1 ファイルを超える本文、各段階での
    中断、アップロード中に変わった本文、リセット。
  - 受信（`SegmentReceiveSyncTest`）: 区分の欠落・遅延・破損・重複と、ベースが持たないフィードの区分。ベースは全部そろって初めて受信済みと
    数えること。区分の間での中断。`BodyFetchSyncTest`: 見える記事だけを取得すること、断片に分かれた本文、消えた、または傷んだファイル、
    従量制の回線、その間の接続解除、実行中の同期と並行して開いた記事。
  - 畳み込みと削除（`FoldSyncTest`、`UnreferencedFilesTest`）: 変わらないものをダウンロードもアップロードもしないこと。小さい区分をまとめること、
    すべてを書き直すこと、本文ファイルを詰め直すこと、なくなったものや壊れたものを作り直すこと。畳み込みがどの時点で止まっても、壊れたものの文章を失わないこと。何かが名指しうる間は区分も本文ファイルも削除しないこと。
  - クラウドから失われた変更（`LostChangesSyncTest`）: ベースや区分を失った世代が 1 週間後に置き換えられること。2 台が同時に気づいても
    勝つのは 1 台であること。一覧だけを根拠にしたり、何を覆うか分からないベースがある間に置き換えたりしないこと。
  - 見えない記事の本文（`HiddenArticleBodySyncTest`）: 記事がどれほど前に削除されていても本文がクラウドに残り、本文を持っていた端末がすべて
    いなくなっても、その後に参加した端末に、記事が再び見えるようになれば届くこと。どの到着順でも同じであること——削除を知らないスター、削除の
    取り消し、スター付きの行と見えない行の統合、離れた世代から受け取ったスター。
  - 本文の名前（`ArticleBodyTest`、`ArticleBodyHashesTest`、`ArticleBodyNameMergeTest`、`TransportBodyNamesTest`、
    `SchemaV4MigrationTest`）と、ファイルのスキーマと検査（`BodyFilesTest`、`SegmentFilesTest`）。
- スキーマのバージョン 5: `SchemaV5MigrationTest`（既存の削除は判断の基を持たない）と、形式 4 の転送ファイルを持つ世代を
  置き換えずに使い続けること（`ChainedVectorSyncTest`、`TransportFilesTest`）。
- 複数端末のシミュレーション（`SyncSimulationTest`。時計のずれ、複製、ファイルが漏れる一覧、ファイルを失い、壊し、拒むストレージは
  `SyncSimulationFaultTest`）: 自分の DB を持つ 3 台が、一覧が遅れ、名前が重複し、削除済み
  ファイルが出続ける 1 つの `FakeCloudStorage` を共有する。シード付きの乱数による操作（`MockEngine` のフィードに対する
  `FeedRepository` での購読・購読解除、名前の変更、フォルダー、タグ、既読・未読、スターの付け外し、キャッシュ削除、
  グローバル設定）が、ランダムな順の同期、すべてのフック地点での同期の中断（その後に再起動）、注入した一時的な
  クラウドの失敗、畳み込みやガベージコレクションの削除の中で走らせる別の端末の同期、数日単位の時計の進み、1 回の
  リセットと入り混じる。何も変わらない一巡まで全員が同期した後、すべての端末が同じ観測可能な状態を示し、誰かが
  書いたすべてのフィールドグループが最新の書き込みを保ち（毎手順の後に全端末の行から作るオラクル——つまり失われた
  変更が無いこと）、送り残しが無いことを確かめる。中断、割り込み、畳み込み、削除、2 つの世代を実際に通ったことも
  確かめるので、空振りで通ることはない。2 つ目の実行は、最初の端末が移行する差分同期以前のクラウドから始まり、
  古いビルドが時々スタブの上に完全な DB を書く（Google Drive の場合）。最後にスタブが戻り、すべての端末が差分同期以前の
  行を持ち、スタブのリビジョンを記録していることを確かめる。
- 同期のマージ中のアプリ自身の処理（`WritesDuringSyncMergeTest`）: 端末 B の受信マージを、書き込みロックを取った
  直後で止め（`DatabaseMerger.afterMergeLockTaken`、デスクトップのみ）、止めている間に操作を始める。UI が行う書き込み
  （既読・未読、スター、すべて既読、フィードの移動、フォルダーの並べ替えと名前の変更、タグの作成、購読解除、グローバル
  設定）はロックを待ち、マージのコミット後にすべて反映され、`LocalWriteFailed` は出ず、マージが持ち込んだ行も揃って
  いる。検索はマージを止めている間も答え、そのときに始めた更新は後で記事を保存する。`busy_timeout` を超えて待つことに
  なる書き込みは、`LocalWriteFailed(BUSY)` として 1 回だけ報告され、何も変えず、同期の後にやり直すと成功する。
- 純粋な規則（commonTest の `TransportCoverageTest`）: ベースがベクトルや名前で何を覆うか（複製の重複は含意しない）、
  覆われた差分がいつ回収してよい古さになるか、厳密な順序としての支配（列挙された複製のコピーはベクトルだけでは
  満たせない）、ベースのキャッシュ、ポインタの解析（新しい形式は `SchemaVersionException`、使えないものは
  `CloudDataIncompatibleException`。`"created"` は往復し、JSON の真偽値 `true` のときだけ真、無ければ偽で、未知のフィールドは
  無視する。`"replaced"` は世代の id か `null` として往復し、無ければ書かず、`null`・数値・不正な id は「不明」と読む。`"discarded"` は順序どおり各組 1 回で往復し、空なら書かず、不正な項目は読み飛ばし、`discardsToCarry` は `"replaced"` の組を加え、`trimDiscarded` は上限を超えたときだけ、確認できた項目だけを古いものから落とし、最大を超えるなら残りを古いものから引退させ、検索や引退の失敗では失敗する）、記録した送信の符号化、`NetworkUsagePolicy.compactionAllowed`。`TransportFilesTest`
  は、畳み込みが覆った差分ごとに既知で最も早い作成時刻を保つことと、`finalizeBase` が古い差分だけでベクトルを伸ばし
  複製のコピーを列挙したまま残すことを検証する。
- 読書状態の遅延同期（`SyncRepositoryTest.kt`）：`scheduleDeferredSync` は長い窓を待ち、`scheduleSync` は短い窓を使い満了後に短い窓へ戻ること、構成の変更が保留中の遅延窓を縮めて 1 回の同期にまとめること、`flushPendingSync` は保留があるときだけ同期し実行中の同期を待つこと、キューに残るローカル書き込み（`PendingLocalWrites`。成功・失敗・破棄のいずれでも数え終わることを `SettingsRepositoryTest`・`SerialWriteQueueTest` で確認。既読・スターの書き込みは `HomeViewModelTest`）を上限付きで待つこと、`flushOnLeavingForeground` がアプリ自身の起動の印をスキップすること（`ExternalAppLaunchTest`）、未同期フラグがエラー結果・例外・キャンセルを越えて残り同期中の変更で立て直されること。`SyncSchedulerTest` は既定の `scheduleDeferredSync` の委譲。`ArticleRepositoryTest` は状態が変わらない既読・スターの書き込みが打刻も同期予約もしないこと。`RefreshCycleRunnerTest` は起動時サイクルの更新後の `scheduleSync`
- セットアップが完了するまで設定ファイルを作らないこと：`SettingsRepositoryTest`（変更・id の振り直し・`flush`・`close` は
  `completeSetup` まで何も書かず、`completeSetup` はそれまでの変更も書くこと。先に待っていた保存。失敗したらセットアップは
  未完了のままであること）、`LocalSettingsStoreTest`（保存に失敗しても以前のファイルが残る、無かったなら無いまま）、`KeryxSdkTest`
  （セットアップ中に終了すると、次もセットアップが出る）。設定の保存が要る desktopTest は `SetUpSettingsStore`
  （`testing/src/desktopMain`。JVM 専用）から始める。これを使えない commonTest や Apple のテストは、`KeryxSdkTest` と同じく、
  先に `LocalSettingsStore(dir).save(...)` でファイルを書くか、`SettingsRepository.completeSetup()` を呼ぶ。
- ローカル書き込みの失敗（`error-design.ja.md` の「ローカル書き込みの失敗」参照）：`LocalWriteFailureDesktopTest`（実際の JDBC ドライバの例外——書き込みロックの取り合いに負けた、`max_page_count` を使い切った、読み取り専用の接続——から BUSY / DISK_FULL / OTHER に分類されること。包まれた原因と SQLite 以外の失敗も）、`LocalWriteFailureAppleTest`（拡張コードを含むリザルトコードの対応）、`LocalWriteFailureDeviceTest`（androidDeviceTest。`MergeFailureClassificationDeviceTest` と同じく `android.database.sqlite` の例外を直接作って確認）。`LocalWriteFailureReporterTest`（分類ごとの通知のレベル・文言・`ShowInfoDialog` のアクション、同じ分類は 1 件にまとまること、`runLocalWrite` の戻り値と、キャンセルは通知せずに伝わること）。`NotificationTextsTest`（行の文言とダイアログ本文の解決）。`SerialWriteQueueTest`（失敗した書き込みは `onFailure` だけを実行し、次の書き込みは実行され、uncaught 例外が出ず、保留数が 0 に戻ること）。`HomeViewModelWriteFailureTest`（未読にする・選択・本文読み込み中の選択・Starred でのスター解除・すべて既読のそれぞれで、ピン・選択・intent が DB の値に戻り、通知が 1 件出ること。元に戻す前にした新しいスター操作が上書きされないこと。取り消し処理が読み直してから適用するまでの間に完了した、絞り込み全体の「すべて既読」も上書きされないこと）。`FeedListActionsTest`・`HomeViewModelTest`（フォルダ・タグの削除は、書き込みが成功してから絞り込み・選択している行・折りたたみ・展開の状態を変えること。失敗したときはどれも変えず、通知されること。購読解除も同様で、失敗したときは開いている記事もそのまま残ること）。`TagRepositoryTest`・`FolderRepositoryTest`（`createTagAndAttach`・`createFolderAndMoveFeed` は割り当てに失敗すると何も残さないこと、新しいフォルダではフィードが先頭に、再有効化したフォルダでは残っていたフィードの後ろに置かれること）。`SettingsRepositoryTest`・`PreferencesControllerTest`（グローバル設定の書き込みの失敗が通知され `onFailed` だけが実行されること、表示が保存済みの値に戻ること——読み直しも失敗したときは、読めるようになった時点で戻ること——、同じ設定へのより新しい変更は上書きされず、繰り返し中の読み直しもそこで止まること）
- 名前によるフォルダ・タグの作成（`FolderRepositoryTest` / `TagRepositoryTest`）：呼び出しの途中で別の書き込み元——同期マージや、同時に走る別の作成——が入れた同名の行（`testing/` の `SameNameInsertingDriver`。名前による最初の検索の直後に、既に同名の行がなければ挿入する）を、重複して作らずに再利用すること。`createFolder` / `createTag` と、作成と割り当てをまとめた版のそれぞれで確認する。同名の行が複数あるときにどの行を再利用するか——正規の行（生きている行を優先し、次に `created_at`、最後に `id`）であること。生きている行でも削除済みの行でも、その名前へのリネームが成功すること（もう `UNIQUE(name)` は阻まない）。あわせて作成が保つ値：新しいフォルダは末尾に追加されること、生きているフォルダと同じ名前で作ると末尾に移ること、有効化したタグは並び順と `created_at` を保つこと、色を指定すれば置き換わり、指定しなければ元の色のままであること
- 1 ミリ秒の中での削除と、それを打ち消す操作（時刻を固定し、`TagRepositoryTest` / `FolderRepositoryTest` ではタグ・フォルダの削除と作り直し、`FeedRepositoryTest` では購読解除と再購読）：時刻（`updated_at`、`deleted_updated_at`）がそれでも必ず増えること。`DeletedItemFallbackTest` / `HomeViewModelTest` では、削除の保留中の切り替え要求が、要求した時点と新しい一覧の値が届くたびに生存を確かめ、同じミリ秒の中で作り直されたときや、要求した時点ですでに作り直しが表示されていたときに破棄されること。そのため、後から別の経路で削除されても選択が動かないこと
- 購読と、同じフィードの更新（refresh）との競合（`FeedRepositoryTest`）：先読みの後に入った更新は、検証用ヘッダーも記事の本文も残り、購読だけが取得した記事は追加されること。先読みの後に何も書かれていなければ、取得した本文で上書きされること。購読のフィード行の書き込みが終わって記事の書き込みが始まるちょうどその時点に更新が確定しようとしても（ファイルの DB を使い、`BeforeFirstArticleInsertDriver` で更新を別スレッド、つまり別コネクションから割り込ませる）、2 つの書き込みが 1 つのトランザクションなので、更新の検証用ヘッダーの横に購読の古い本文が残ることはないこと。OPML のインポートで、先読みがバッチの件数を読んでから行を読むまでの間に、バッチの書き込みと更新が確定しようとしても（`BeforeFeedByUrlReadDriver` でバッチの書き込みを別スレッドから割り込ませる）、バッチの書き込みと先読みの読み取りが互いに排他される（`SubscribeBatch`）ので、先読みがその古いバッチの書き込みを基準にしてしまうことはないこと
- 世代の最初のベースの日付（`ServerClockSyncTest.kt`）：端末の時計が進んでいればサーバー時刻になること（接続もリセットも成功し、後の畳み込みがそのベースに取って代わる）、遅れているかサーバー時刻がわからなければ端末の時計になること、問い合わせが失敗したら何も送らないこと
- 失敗した同期のやり直し（`SyncRetryTest.kt`、仮想時刻）：やり直すものとやり直さないもの、延びていく待ち時間、時間が来る前に取り消されたやり直しと、受け取った後に接続が切れたやり直し、通知、ネットワークゲート。`SyncDevice` は `retriesFailedSyncs` を設定しない限り何もやり直さないので、ほかのテストに頼んでいない同期が割り込むことはない
- 自動同期の抑制ゲート（`SyncRepositoryTest.kt`：`AUTOMATIC` トリガーの同期が `autoSyncSuspended` 中はスキップされること、`MANUAL` は決してゲートされないこと、`scheduleSync()` も同様に抑制されること、成功した同期／リセット／`clearSyncFailureState()` でゲートがクリアされること——`SchemaVersionException` は意図的にゲートを一切起動しない）
- アプリ内アップデートのパイプライン:
  - `UpdateCheckerTest.kt`：`assets[]`/`body` を `asset`/`releaseNotes` へパースすること、`sha256`
    以外や不正な `digest` はアセットなし扱いになること、`state` が `"uploaded"` でないアセットは
    除外されること。
  - `UpdateAssetSelectorTest.kt`：`InstallKind` ごとのアセットのサフィックス一致、リリースに何が
    含まれていても `.aab` は絶対に選ばれないこと。
  - `UpdateInstallPolicyTest.kt`：`InstallLocation` × アセット → `UpdatePlan`、および
    `canInstallAndroidApkUpdate` のプラン種別／OS 同意状態によるゲーティング——`AndroidUpdateInstaller`
    の判断のうちここだけ純粋関数として切り出してあるのは、`androidMain` 自体には JVM でテスト
    できるユニットテストのソースセットが存在しないため（下記「既知の未カバー範囲」参照）。
  - `UpdateDownloaderTest.kt`：ホストの allowlist（先頭ドット必須のサフィックス一致、生 IP や
    紛らわしいホスト名を拒否）、`MAX_REDIRECTS` で頭打ちになる手動リダイレクト追従、digest や
    サイズの不一致時に `.part` ファイルも本体ファイルも残らないこと、進捗通知が単調に増加して
    `bytesTotal` に到達すること。
  - `UpdateStateMachineTest.kt`：`Ready` が `UpToDate`／同一バージョンの再チェックでは潰れないが、
    より新しいバージョンでは潰れること、`Downloading`/`Verifying`/`Installing` には一切割り込まれ
    ないこと。
  - `UpdateRepositoryTest.kt`：`startDownload()` を2回呼んでもダウンロードは1本だけ開始されること、
    `cancelDownload()` が `.part` ファイルを削除し `Failed` ではなく `Available` に戻すこと、sweep
    が進行中の `.part` と現在の `Ready` ファイルを保護しつつそれ以外を削除すること、より新しい
    バージョンのチェックが旧 `Ready` バージョンのディレクトリを削除すること。
  - `ReleaseNotesTextTest.kt`。
- デスクトップの自己置換／インストーラースクリプト:
  - `UpdateScriptWriterTest.kt`：生成されたスクリプト本文そのものをテンプレートごとに検証——退避
    してから削除する順序、配置に失敗した際のロールバック分岐、旧コピーの削除を許可する前の
    ヘルスチェック。
  - `DesktopUpdateInstallerTest.kt`：`canInstall` の `InstallKind`／アセット種別ごとのゲーティング、
    macOS/Windows/Linux の自己置換と Windows MSI 経路それぞれで実際に起動されるコマンドライン一式を、
    実際には何も起動しないフェイクの `ProcessLauncher` 経由で検証すること、バージョン不一致や実行
    権限の無い展開済みバンドルはランチャーが呼ばれる前に失敗すること、書庫を拒否する
    `ArchiveExtractor` も同様にランチャーより手前で失敗し、その理由が呼び出し側まで伝わること、
    展開開始前に古い `extracted/` ツリーが消されること、`readPlistStringValue` の境界（ファイル・key・
    `<string>`・`</string>` のいずれかが無ければ `null`、値から制御文字が除かれ `MAX_PLIST_VALUE_LENGTH`
    で切り詰められること）。
  - `ZipExtractorTest.kt`：zip slip の拒否、`maxBytes` の上限、指定したエントリだけ実行ビットが
    復元されること、および同じ2つのガードを `validate` 経由でも検証すること（`validate` はさらに、
    解決先としてしか使わない展開先ディレクトリを作らないこと）（エントリ数上限自体——
    `ZipExtractor.kt` の `MAX_ZIP_ENTRIES`、10万——はどちらの関数についても未検証: 実際に10万件超の
    エントリを持つ ZIP をユニットテストで生成・展開することになるため、実用的なフィクスチャが
    作れない）。
  - `FileSystemExtrasTest.kt`/`InstallLocationDesktopTest.kt` を `setExecutable`/
    `isDirectoryWritable`/`move`、`copyTree` が symlink（ファイル・ディレクトリとも）をたどらず
    リンクのまま複製すること、OS ごとの `InstallLocation` 判定向けに拡張したもの。
- `ui/common/`／`ui/theme/` 配下の共有 Compose コンポーネントとテーマ（例: `KeryxTextFieldTest`、
  `KeryxDialogTabsTest`、`KeryxSearchBarTest`、`ListRowHeightTest`、`SelectionBackgroundTest`、
  `IconBadgeTest`、`KeryxThemeTest`、`PlatformThemeTest` ——全体でおよそ20ファイル）
- 起動時/バックグラウンドのメンテナンス処理のオーケストレーション（`StartupMaintenanceTasksTest`、
  `RunMaintenanceStepTest`、`ActivityCenterTest`）と、ログ・秘匿情報の取り扱い
  （`SanitizeForLogTest`、`UntrustedTextTest`、`TokenBackupExclusionTest`、`SecretStoreTokenStorageTest`）

この一覧を超えて、`SchemaTest` / `SyncMergerTest` / `SyncRepositoryTest` の失敗は DB スキーマ・マージ SQL・同期オーケストレーションの退行を意味するので特に注意する。

既知の未カバー範囲:

- `SettingsViewModel.exportOpml`/`importOpml` は今やテスト用シーム（`FileSelector`、テストでは `FakeFileSelector` でフェイク化）を持ちカバー済み——未カバーのまま残るのは、ネイティブダイアログが実際に表示される部分（本物の `JFileChooser`/`FileDialog` にはディスプレイと人手が要るため、下記の手動確認に留まる）と、`FilePicker.desktop.kt` の `resolveDialogOwner()` を実ウインドウに対して動かす部分（委譲先の純粋な `chooseDialogOwner` の選択ロジックのみテスト済み）である。
- `OAuthConnectFlow.connect()` のブラウザー起動〜コールバック待受〜コード交換部分（`BrowserOpener`/`LoopbackRedirectTransport` の実I/Oに依存し、シームなしにはモック不可。App Key 空チェックで即エラーになる分岐のみ `OAuthConnectFlowTest` でカバー済み）、`DatabaseDriverFactory.create()` そのもの（`AppDirs.appDataDir()` を直接参照しておりテスト用のディレクトリ差し替えができない）——ただし本質的な部分である接続設定は `sqliteConnectionProperties()` として切り出され、`SqliteConnectionPropertiesTest` が実ファイル DB に対して検証しており （`inMemoryDb()`/`fileDb()` もこれを使ってドライバを組み立てる）、こちらはカバー済み。
- ダイアログの自動サイズ調整は「どのサイズを要求し、再適用すべきか」という判断は`WindowGeometryTest` で全てカバーされるが、その*適用*（実 `DialogWindow` への反映）はネイティブ peer を持つ OS ウインドウが必要なため、下記の目視確認に委ねている。
- **実際には未カバーではない——対比として記載:** フィード/フォルダーの並び替えジェスチャー（`ui/home/FeedListDragController.kt`/`FeedListDragGestures.kt`）は、OS レベルの DnD ではなく自前実装の Compose ネイティブなドラッグであり、まさにこの部分を直接テスト可能にするためにそうなっている: `FeedListDragTest.kt` が `performMouseInput`/`performKeyInput` を使って実際にエンドツーエンドで検証する（ドラッグによる並べ替え、しきい値判定、フォルダー/タグへのドロップ、ドラッグ中の右クリック、ゴーストのライフサイクル、Escape によるキャンセル）。並び替えの計算ロジック自体（`ReorderUtil.kt` のトップレベル関数 `reorderIds`）と、それを使う`FeedRepository.moveFeed`/`FolderRepository.reorderFolders` は通常どおりテストする。
- Linux の SNI トレイでは `SniConnection`（接続・バス名取得・export・登録・再登録・close）が実セッションバスと稼働中の `org.kde.StatusNotifierWatcher` を必要とするため CI では不可。同様に`NewIcon`/`NewToolTip`/`LayoutUpdated` の実配送（*発火の判断*はカバー済み）、`NameOwnerChanged` からの再登録経路、ホスト起点の `Activate`/`Event` が dbus-java のワーカースレッド経由で届くこと、`LinuxNotifier.notify` の実デーモンへの配送、`LinuxTray` コンポーザブルの結線もテスト不可。パネル上で実際に透過して見えるかは本質的に目視確認になる。
- KDE Global Menu も同様: `X11WindowId.findOwnWindowId()`（実 X サーバーと `_NET_WM_PID` を持つマップ済みウインドウが必要）、実際の `AppMenuConnection` の connect/detect/`RegisterWindow`/reregister/`close` の往復、KWin/Plasma が実際に `_KDE_NET_WM_APPMENU_*` を書き込みパネルウィジェット／タイトルバーボタンがメニューを描画すること、`startMinimized` の XID タイミング/リトライ経路、Compose 自身の `MenuBar` ショートカット処理が本当にフレームアタッチに依存するか（手動で検証済み）、実際の `MenuShortcutDispatcher` の Ctrl+M/N/W/,/Q/R 捕捉が `KeyboardFocusManager` 経由で動くこと——いずれも未カバー（委譲先の純粋なマッチャーのみテスト済み）。
- Android 側では、「実行」節にある計装スイートが届かない範囲の大半はまだ未カバーである: `WorkManager` の実際の定期ジョブスケジューリングと実行（純粋なスケジュール算出ロジック `BackgroundRefreshSchedule.kt` のみテスト済み）、`NotificationManagerCompat` 経由の実通知投稿、そして `AndroidUpdateInstaller` の `PackageInstaller` セッション／`BroadcastReceiver`／`canRequestPackageInstalls()` の扱い（委譲先の純粋なプラン／同意判断である `canInstallAndroidApkUpdate` のみテスト済み——上記「アプリ内アップデートのパイプライン」参照）。
- **実際には未カバーではない——対比として記載:** Storage Access Framework のファイルピッカーの書き込み失敗経路、Keystore を使ったトークン保存のフォールバック経路、Play 開発者サービスで一部のスコープしか許諾されなかった Google Drive の同意結果は**カバーされている**——それぞれ `FilePickerDeviceTest.kt`、`KeystoreTokenStorageDeviceTest.kt`、`:androidGms` の通常の JVM ユニットテストである `PlayServicesGoogleDriveAuthTest.kt`。同意画面リクエストのスロットの寿命も `AndroidAuthorizationHostDeviceTest.kt` でカバーされている（上記「構成」の `androidDeviceTest/` と `androidGms/src/test/` 参照）。
- 同様にデスクトップ側でも、自己置換／`msiexec` スクリプト（`UpdateScriptWriter` の出力）を実際に実行する部分は手動確認のみ——生成されたスクリプト本文そのものは直接検証しており、`DesktopUpdateInstaller` はテスト内で実際にスクリプトを起動することがない（上記のフェイク`ProcessLauncher` を参照）。詳細は下記「アプリ内アップデート」を参照。この経路にはさらに*ユニット*テストでは到達できない箇所が2つあり、それぞれ別の形でカバーしている。
- `DittoArchiveExtractor` が実際に `ditto` を実行する部分は `ArchiveExtractorTest.kt` の`isMacOs` ゲート付きテストがカバーしている（`ci.yml` の `build` ジョブの `macos-latest` レッグが実行するので実際に走る。Linux / Windows のランナーには `ditto` が無く、インストーラー自身のテストは既定で`InProcessArchiveExtractor` を注入する）。実署名済みの `.app` が`zip -ry` → `ditto` → `codesign --verify --strict --deep` の往復を通ること自体は macOS **かつ**jpackage バンドルを要し、どのテストソースセットにも用意できない——そこで `ci.yml` の「Verify packaging (macOS)」ステップがビルドしたてのアプリイメージに対してまさにその往復を実行し、symlink の数が変わらないことと展開後のバンドルが検証を通ることをアサートする。対になるのが`createDistributable` 自身の `verifyMacOsBundleSeal`／署名特性のガードで、zip より*前*の段階でバンドルが既に壊れていればビルドを失敗させる（[build.ja.md](build.ja.md) 参照）。両者により、当初の欠陥のどちらの半分も気付かれずリリースへ届くことはない。
- `FileSystemExtras.move` のボリューム跨ぎフォールバックも同様にテストから到達できない（2つ目のファイルシステムを用意できない）ため、その委譲先であるリンク保持コピーを `copyTree` として切り出し、直接テストしている。
- デスクトップでは、`LibSecretTokenStorage` の実際の libsecret バインディング——`libsecret-1.so.0` の `Native.load`、`SecretSchema`／`GError` の JNA 構造体、`org.freedesktop.portal.Secret` への実際の D-Bus ラウンドトリップ——は実機の Linux デスクトップセッションが必要で、意味のある形で動くのは Snap パッケージ内だけである。その背後にある `LibSecretAccess` seam（store/lookup/clear の成功・失敗）だけが `LibSecretTokenStorageTest` でテストされており、`KeyringAccess`／`KeyringTokenStorageTest` や `CommandRunner`／`SecurityCliTokenStorage` と同じ切り分け方である。手動で確認すべき内容は `build.ja.md`「Linux Snap パッケージ」の手動検証手順を参照。

## 手動確認（UI）

`./gradlew :composeApp:run` で起動して 3 ペイン UI・テーマ切替・フィード追加・検索を目視確認する。
`FeedListDragTest.kt` がドラッグの機構自体（並べ替え・しきい値判定・フォルダー/タグへのドロップ・
右クリックガード・ゴーストのライフサイクル・Escape）をエンドツーエンドでカバーしているが、
実際の画素レンダリング（色・アニメーションの滑らかさ・実コンテンツ上でのゴーストの見え方）は本質的に
目視確認になるため、以下も併せて確認する:

英語ロケールを強制した状態でも一度起動し直し —
`JAVA_TOOL_OPTIONS="-Duser.language=en -Duser.country=US" ./gradlew :composeApp:run`
（または OS の表示言語を英語に切り替える）— ラベルが全体的に英語で表示されること、件数1件・
2件以上それぞれで複数形の文言（Add Feed のプレビュー件数・成功/失敗件数、OPML インポート結果、
トレイの新着通知）が正しく出し分けられること、設定の「Website」リンクが `/en/` のページを
開くことを確認する。`StringsXmlParityTest` は翻訳漏れをリソースレベルで検出するが、文脈上の
不自然な言い回しはこの目視確認でしか検出できない。

- フィードの行やフォルダーヘッダーを押し下げてから、ドラッグ開始しきい値
  （`FeedListDragGestures.kt` の `Modifier.feedListReorderDrag`）未満しか動かさない場合はドラッグが
  始まらないこと——その行は通常どおり単純なクリック（選択）として扱われ、リストのどこにも
  ドラッグゴーストやドロップ先のハイライトが表示されないこと。しきい値を超えて動かすとドラッグが
  始まること。
- ドラッグ中は Compose 側で描画したチップ状のゴースト（アイコン＋タイトル）がポインターに追従して
  表示され、macOS/Windows/Linux で同じ見た目になること — ドラッグが OS レベルの DnD を一切使わない
  ため、Linux も含む。チップが明るい背景・暗い背景のどちらでも視認でき、どのプラットフォームでも
  OS の禁止（no-drop）カーソルが一切表示されず、通常の矢印カーソルのままであること。
- チップは半透明になっており（`FeedListDragController.kt` の `DRAG_GHOST_ALPHA`）、下に隠れている
  行やハイライトが完全には隠れず透けて見えること。実際にドロップを受け付ける位置の上では
  ニュートラルな色味だが、空白・セクションヘッダー・（フォルダーをドラッグしている場合の）そのフォルダー
  自身の上など、ドロップできない位置に来ると `error`/`errorContainer` 系の色味に変わること — この
  切り替えがライト/ダーク両テーマで見た目にはっきり分かること、また有効な行に出入りした瞬間に
  遅延や古い色味の残留なく追従することを確認する。
- フィードやフォルダーをフィードペインの右端を越えて記事一覧側へドラッグすると、たまたま何らかの
  行の高さと一致していたとしても垂直位置に関わらずゴーストが禁止（`error`）色になり、その位置で
  離してもフィード移動・並べ替え・タグ付与が一切適用されないこと（`FeedListDragController.kt` の
  `isWithinHost`。`FeedListDragTest.kt` の `draggingOutsideTheHostHorizontallyNeverAppliesADrop` で
  回帰テスト済み — 行の当たり判定は垂直方向のみで行っているため、隣のペインを実際に除外しているのは
  この水平方向のチェックであり、たまたまハイライトが一致しなくなるからではない）。
- ドラッグ中に右クリックしてもコンテキストメニューは開かず、ドラッグも中断されないこと。そのまま
  ドロップすれば通常どおり完了すること。
- フィードペインの縦スクロールバーのつまみをドラッグすると通常どおりリストがスクロールし、
  ドラッグしきい値を超えて動かしてもフィード/フォルダーのドラッグが始まらないこと。
- ドラッグ中に Escape を押すと、並べ替えを適用せずに即座にキャンセルされゴーストが消えること。
  ドラッグ中でない場合の Escape はドラッグ処理に飲み込まれないこと。
- ドラッグ中に Alt-Tab などでウィンドウのフォーカスを失っても同様にキャンセルされること。
- フォルダーをドラッグして順序を入れ替え、アプリを再起動しても順序が保持されること。
- フォルダー内のフィードをドラッグして順序を入れ替え、再起動後も順序が保持されること。
- 「フォルダーなし」グループ内でのフィード並び替え。
- フィードを別フォルダー（および「フォルダーなし」グループ）の任意の位置（横線の位置）にドロップする:
  ホバー中はヘッダーが `secondaryContainer` で塗られ `secondary` 色（緑）の枠線が付くこと、フォルダー
  移動と位置決めが同時に反映されること、「+」バッジは表示されないこと（移動には「追加」の意味がない）。
- 「フォルダーへ移動」ダイアログでの移動が、移動先グループの末尾に追加されること。
- フィードをタグ行にドラッグしたとき、フォルダーのドロップ先とは**異なる**色
  （`tertiaryContainer` / フォルダーは `secondaryContainer`）でハイライトされ、`tertiary` 色（青）の
  枠線が付き（フォルダーは `secondary` 色（緑）の枠線）、ホバー中はタグの色ドットが塗りつぶしの「+」
  バッジに入れ替わること——ダークモードを含め、フォルダーの「移動」ハイライトともドラッグゴースト自身の
  ニュートラルなチップとも一目で区別できること。ドロップするとフォルダーから移動させずにタグが付与され、
  既に付いているタグに再ドロップしても何も変わらないこと。展開したタグの下のフィードの上にドラッグしても、
  そのタグの行が同じようにハイライトされ、ドロップするとタグが付与されること。空白の上では何も
  ハイライトされず、ポインターは通常の矢印のままであること——ドラッグが OS レベルではないため、
  特別な「ここにはドロップできない」カーソルは無い。
- タグのシェブロンで展開すると、そのタグが付いたフィードが直下に一覧表示されること
  （複数タグを持つフィードは展開中のタグごと＋所属フォルダーの分だけ重複表示されるが、これは仕様）。
  展開/折りたたみ状態が再起動後も保持され、タグの初期状態は折りたたみで、タグを削除しても展開状態が
  残らないこと。
- 展開したタグ配下のフィードを右クリック →「タグを設定」サブメニューでそのタグのチェックを外すと、
  そのタグからのみ外れること（フォルダー所属や他のタグは変わらない）。そのフィードをタグ一覧から
  フォルダーや別のタグへドラッグして移動/付与できること。
- スクロールが必要なほど長い購読リストで、ドラッグ中のフィード（および別途フォルダー）をフィード
  一覧の上端・下端付近で保持する: その方向にリストがオートスクロールし、ポインターが端に近いほど
  速くなり、中央のデッドゾーンで止まり、リストのどちらの端でもエラーなく止まること。ドロップは
  オートスクロール後に挿入線が示す位置に着地し、ドラッグがドロップ/リリースされた瞬間にスクロールが
  止まること——さらに一瞬でも動き続けてはならない。ペイン自身のスクロールバーとドラッグゴーストは
  通常どおり動作し続けること。
  特に、「フォルダー」/「タグ」のセクションヘッダー、「タグ」の上の区切り線、上部のサイドバー行を
  横切る間もスクロールが滑らか（カクつきや途切れが無い）であることを確認する——フォルダー/フィード行を
  スクロールしている間だけでなく。
- 「フォルダー」/「タグ」のセクションヘッダーはスクロール中に固定表示される（VSCode のエクスプローラー
  のような挙動）ので、各ヘッダーが下をスクロールしていく行をちらつきや透けなく視覚的に
  覆っていること、そしてフィードやフォルダーをドラッグしてポインターが*固定表示中の*ヘッダー上に
  乗ったとき、ホバー/ドロップ先がそのヘッダーの背後に隠れているどの行でもなくヘッダー自身の行に
  解決されることを確認する——さらに、次のセクションのヘッダーが上端に到達した瞬間に固定表示が
  正しく引き継がれることを確認する。
- **オートスクロールで初めて見えるようになった行へ、ウィンドウの外に出ることなくドロップする**: タグ
  セクションよりずっと上からフィードのドラッグを開始し、下端付近で保持してタグがスクロールして
  見えるようになったところで直接その上にドロップする——タグがハイライトされ、1回目の試行でドロップが
  成功すること。ドラッグ開始時には画面外にあったフォルダーへのドロップでも同様に繰り返す。
  （ペインが単一の集約されたドロップターゲットを持つのはこのためである: ドラッグ開始後に
  オートスクロールで現れた行も、他の行と同じようにドロップを受け付ける。）
- ドラッグ中のフィードを**折りたたまれた**フォルダーのヘッダー上で約1秒ホールドする: フォルダーが
  自動的に展開し（Finder/エクスプローラー風のスプリングロード）、その配下のフィードがドロップ先になり、
  ドロップ後もフォルダーは**展開されたまま**であること——シェブロンをクリックした場合と同じ永続状態に
  なる。単にヘッダーを通過するだけ（他へ向かう途中）では展開されないこと、また*フォルダー*を別の
  折りたたまれたフォルダーのヘッダー上にドラッグした場合（並べ替えジェスチャー）も展開されないこと。
- **(Linux, X11 / Wayland)** ドラッグゴーストとドロップの挙動が、この 2 つのセッション種別間で
  区別できないこと — 上記の並べ替え/フォルダーへのドロップ/タグへのドロップの確認を
  Plasma X11 セッションと Plasma Wayland（XWayland）セッションの両方で行い、同じ挙動になることを
  確認する（この手作りの Compose ネイティブドラッグにより、どちらのセッション種別でも
  XDnD/XWayland のカーソル調停が一切発生しないため、Wayland 上でもドラッグ中に OS の禁止マーク
  「no-drop」カーソルは表示されない）。

並行フィード更新（並行取得＋直列書き込み、`FeedRepository.refreshAll`）の中核となる並行動作
（取得のオーバーラップとフィードごとの書き込み完全性）は `refreshAllFetchesFeedsConcurrentlyAndAppliesEveryWrite` が、
編集の巻き戻しが起きないことは `refreshAllDoesNotRevertConcurrentUnsubscribe` /
`refreshAllDoesNotRevertConcurrentReorder` が自動テストで担保している。目視が必要な UI / エンドツーエンドの
部分のみ、複数フィードを購読した状態で以下を目視確認する:

- 多数のフィードで「すべて更新」した際、記事が最後に一括ではなくフィード単位で逐次表示され、
  最終的なリスト順序が安定していること。
- フィードエラー / 301・308 の URL 変更 / 410 Gone の各通知が従来どおり発行され、未取得の
  ファビコンが更新後に補完されること。

差分同期（[sync-architecture.ja.md](sync-architecture.ja.md) の「同期フロー」参照）は `SyncRepositoryTest` と複数端末の
シミュレーションテストがエンドツーエンドで押さえているが、それは `CloudStorage` の Fake に対してのみである。各実プロバイダが
ファイルを（全ページ）漏れなく一覧し、自身の書き込みから使えるリビジョンを返し、古いリビジョンでのリビジョンチェック付きの
置き換えを拒否することは MockEngine のテストでは証明できないので、接続済みの各プロバイダ（Dropbox / OneDrive /
Google Drive / Nextcloud）ごとに1回、手動で確認する:

- 同期した直後に、双方とも何も変更せずもう一度同期する: 2 回目はファイルを 1 つも転送しないこと。ログにはポインタと
  スタブのメタデータ確認と一覧取得だけが出て、プロバイダの操作履歴に新しいファイルが現れないこと。
- 記事1件の既読状態を切り替えて、読書状態の 5 分の窓を待つ（ウィンドウをトレイへ隠す・アプリをバックグラウンドへ送ると即座にフラッシュされる）: 新しい `ks-<gen>-d-…` ファイルがちょうど 1 つ、数 KB の大きさで現れ、何もダウンロードされないこと。代わりにフィードの名前を変更すると約 5 秒後に差分が現れ、保留中の既読の変更も一緒に送られる。
- 各プラットフォームで、記事を既読にしてからアプリを離れる（Android/iOS：ホームへ戻る。Compose デスクトップとネイティブ macOS アプリ：ウィンドウをトレイへ隠す）: 次の更新を待たずに変更が 2 台目のデバイスへ届くこと。Android と iOS では、記事をブラウザで開いて戻っても差分が書かれて**はならない**。
- **2台目のデバイス**で何かを変更してから1台目で同期する: その差分がダウンロードされ、変更が反映されること。
- 記事にスターを付けて一度同期し、両方の端末がスター付きの状態にしてから、どちらも同期する前に端末 A でスターを外し、
  端末 B で外してから付け直す。両方を 2 回ずつ同期する: 両方ともスター付き（後の操作が勝つ）になること。これは両端末の
  時計がほぼ同期している前提である——`starred_at` は各端末自身の時計で刻まれ、マージは大きいスタンプの側を勝たせるため、
  十分な時計のずれは勝者を逆転させる。値が変わらない操作は書き込みも発生しないため（スターの更新は状態が変化したとき
  だけ行われる）、初期状態は両端末の操作が実際に値を変えるものにすること。
- 新しくインストールした 3 台目を接続する: `ks-<gen>-b-…` のベース 1 つと、その後の差分だけをダウンロードし（これまでに
  書かれたすべての差分ではない）、最初のアップロードが小さいこと。
- 畳み込みの閾値を超えるだけの変更をする（またはデバッグビルドで `KS_COMPACT_MIN_DELTAS` を下げる）: 新しいベースが
  現れること。1 週間後（または `KS_DELTA_GRACE_MS` を下げて）そのベースが覆う差分が削除され、その間ずっとオフラインだった
  端末も追いつけること。
- 数百件の記事がある状態で接続する: ストレージに `ks-<gen>-s-…` と `ks-p-…` のファイルができ、どれも約 8 MiB 以下で、
  `ks-<gen>-b-…` が 1 つあること。空の 2 台目を接続する: すべての記事が届き、設定の行に、記事の本文を取得中であることが表示されること。
- 記事を受け取ったばかりの端末で、本文が届く前に（オフラインにして同期を止める）その記事を開く: タイトルと説明が表示されること。オンラインに戻して
  選び直すと、本文が表示されること。
- ストレージに空きがない状態で同期する: 空きを作るよう案内されること。空きを作った後、「今すぐ同期」で待っていたものが送られること。
- アカウントを接続し直して（切断 → 接続）その後の初回同期が正常に動き、新しい端末 ID で全量送信を行うこと。

クラウドデータの破損からの復旧と移行は実際のクラウド接続がエンドツーエンドで必要なため、接続済みの各プロバイダごとに1回、
手動で確認する:

- `ks-<gen>-d-…` ファイルの 1 つを、名前はそのままで任意の非 gzip ファイルに置き換え、別の端末で同期する: 通知センターに
  「同期データをリセット」（`ResetCloudData`）が出て、その同期では何もマージされないこと。リセットを実行すると、新しい世代の
  `keryx-sync.json` と新しいベースが書かれ、古い世代のファイルはそのままフォルダーに残ること。ほかの端末は次の同期で
  再参加し、持っていたものが何も失われないこと。
- 差分をダウンロードして展開し、`sqlite3` CLI で記事 1 件の `read_at` をテキスト値にしてから、再圧縮し、新しい内容に
  ハッシュが一致する名前で再アップロードする: 同じ `ResetCloudData` の通知が出て、アプリがクラッシュしないこと——型の検査の確認。
- **使えない差分同期以前のファイル**: 移行の後、`keryx.db.gz` を任意の非 gzip ファイルに置き換える: すべての同期が
  `ResetCloudData` のエントリーとともに失敗すること。リセットを実行すると、そのファイルを持つ新しい
  `keryx-archive-YYYYMMDD-HHMMSS-<id>.db.gz.bak` が残ってスタブが戻り、どの端末でも再び同期できること。
- **移行**: 差分同期より古いビルドが最後に書いたクラウド（`keryx.db.gz` があり、`keryx-sync.json` が無い）で、このビルドで
  同期する: `keryx-sync.json`、最初のベース、`keryx-archive-YYYYMMDD-HHMMSS-<id>.db.gz.bak` が現れ、`keryx.db.gz` が小さなスタブに
  なること。その後に同期した古いビルドが、アプリの更新が必要だと表示し、何も書き込まないこと。
- クラウドデータが壊れたままの状態で、自動同期を何度か発生させ（既読・スターを何度もトグルする、
  またはバックグラウンド間隔を待つ）、リセットするまでそれ以上ダウンロードが走らない（通信が無く、通知も重複しない）
  ことを確認する。そのうえで、自動同期が抑止されている間でも手動の「今すぐ同期」は実際に同期を試み（再び失敗す
  る）ことを確認する。
- リセットに成功した後、自動同期が再開すること（既読・スターのトグルで実際に同期が走ること）を確認する。

「今すぐ同期」には 3 つの経路——フィードリストのツールバーのクラウドボタン、メニューバーの
フィード ▸ 今すぐ同期（SwiftUI 版の `Commands` も同様）、設定 ▸ クラウド同期のボタン——があり、
いずれも `ManualSync.syncNow()` を実行し、`ManualSync.canSyncNow`（`presentation/ManualSync.kt`）
に従う。判定と委譲は `MenuStateTest`/`HomeViewModelTest`/`CloudSyncControllerTest` がカバーしているが、
画面上で実際に経路どうしが一致することを、プロバイダを接続した状態で確認する:

- プロバイダの接続中・切断中・クラウドデータのリセット中・接続時の初回同期中、および何らかの更新や
  同期の実行中は、ツールバーのボタン・フィードメニューの項目・設定のボタンがすべて無効になり、終わると
  3 つそろって有効に戻ること（メニューバーは設定を開いたまま確認する）。
- iOS: 同期中はサイドバーの同期ボタンがスピナーに変わり、終わると元に戻ること。その間、隣の「＋」
  ボタン・設定ボタン・バーの glass のまとまりの位置や大きさが変わらず、VoiceOver はスピナーを
  「同期中…」と読み上げること。
- プロバイダにトークンを拒否させてから（例: プロバイダのアカウント設定でアプリのアクセス権を取り消す）
  同期する: 認可エラーが記録されると 3 つとも無効になり、ツールバーのボタンにホバー（Android では
  長押し）すると「サインインの有効期限が切れました — 設定から再接続してください」と表示されること。
  設定 ▸ クラウド同期から再接続すると 3 つとも有効に戻ること。
- 「未読のみ」で Home の記事をいくつか読んでから、設定 ▸ クラウド同期の今すぐ同期を押す: Home に戻ると、
  選択中の記事以外の既読行が消えていること（ツールバーのボタンを押したときと同じ）。
- 新しいプロファイルで、初回セットアップをプロバイダの接続で完了する: 再起動しなくても（初回同期の完了後）
  Home の同期ボタン・フィード ▸ 今すぐ同期・設定のボタンが有効で、設定 ▸ クラウド同期にプロバイダが
  接続済みと表示されること。

設定を開く経路はすべて 1 つのルーター `SettingsOpenRequests`（`ui/navigation/`）を通り、初回セットアップの
上にダイアログを開くことは決してない（`SettingsOpenRequestsTest`）。新しいプロファイルでセットアップを
表示したまま確認する:

- トレイのアップデート項目と Help ▸ アップデート項目が無効（ラベルはアップデート状態に追従したまま）で、
  ⌘,／設定…（macOS のアプリメニュー）を押しても何も起きない——設定ウィンドウは現れず、セットアップを
  終えた後になって現れることもない。
- セットアップを終えると、トレイ／Help のアップデート項目は再び有効になり、設定のアップデートタブを開く。

フィードメニューの名前変更・削除項目と、そのキー単体ショートカット（F2——macOS では Return——と
Delete）は 1 つの規則 `feedListItemKeysActive`（`ui/home/HomePaneLayout.kt`）を共有する: キーが効き、
メニューにキーが表示されるのは、フィード一覧がキーボードフォーカスを持ち、テキスト欄がフォーカスを
持っていないときだけ。項目自体は名前変更できるものが選択されていれば常に有効。規則は
`MenuStateTest`/`AppMenuTreeTest`/`KeyboardNavTest` がカバーしているが、ネイティブメニューが実際に
従うことを画面上で確認する:

- フィードを選択してから記事をクリックし、記事一覧にフォーカスを移す: フィード ▸ 名前変更・削除は
  有効だが F2/Delete のヒントが表示されず、F2・Delete を押しても何も起きず、名前変更をクリックすると
  フィード行のインライン編集が始まること。フィード一覧をクリックし直すとヒントが戻り、F2/Delete が
  再び効くこと。
- （macOS）記事一覧にフォーカスがあるとき Return で名前変更が始まらず、フィード一覧にフォーカスが
  あるときは始まること。
- 検索欄に入力中: フィードメニューの項目（フィードを更新・タグ・フォルダーへ移動・フィード URL を
  コピー …・名前変更・削除）が有効のままで、Delete/Backspace はフィードを削除せず検索語を編集し、
  フィード ▸ 名前変更でインライン編集が始まること。SwiftUI 版のフィードメニューも同様に確認する。
- フォルダー内のフィードを選択してから、そのフォルダーを畳む（選択は隠れたフィードに残る）。フィード一覧に
  フォーカスがある状態で F2（macOS では Return）を押す: フォルダーが展開され、フィードの行でインライン編集が
  始まること。もう一度畳んでフィード ▸ 名前変更を使っても同じ結果になること。アプリを再起動してもフォルダーは
  展開されたままであること（手動の展開と同じく、開閉状態はローカルに保存される）。展開したタグの下の行から
  選択したフィードでは、そのフィードの畳まれたフォルダーは展開されないこと。
- フィードを選択した状態で、フィード ▸ タグ ▸ 新しいタグ… とフィード ▸ フォルダーへ移動 ▸ 新しいフォルダー…
  （それぞれのサブメニューの最後の項目で、タグが 1 つもないときにも表示される）が、フィード行のコンテキスト
  メニューの同じ項目と同じダイアログを開き、確定すると新しいタグが付く／新しいフォルダーへ移動すること。
  フィード行のコンテキストメニューが、どのプラットフォームでもフィードメニューと同じ「更新・タグ・フォルダーへ
  移動」の順で並ぶこと。SwiftUI 版のフィードメニュー（「新しい…」の 2 項目）とサイドバー行のメニュー
  （macOS と iOS）も同様に確認する。

記事リーダーのネイティブ WebView（`ui/home/ArticleWebView.kt`）はヘビーウェイトな AWT
サーフェスであり Compose UI テストでは一切ホストできないため、`ArticleDetailPaneTest` がカバーする
バウンズ／無効化状態のチェックを超えた実際の画面上の挙動は目視で確認する必要がある:

- 未選択状態から記事をクリックし、また未選択（あるいは記事の無いフィード）に戻す操作を、本文の
  ある記事・無い記事を交ぜながら繰り返す — ウインドウのどの部分（フィード一覧・記事一覧・ウインドウ
  枠）もフリッカーしないこと。ライト・ダーク両テーマで確認する。
- 未選択時、プレースホルダーのテキストがペインのテーマ背景色の上に中央表示され、デフォルトの白い
  フラッシュが出ないこと。その上のツールバー（スター／既読・未読の切り替え／ブラウザで開く／URL コピー）は
  表示されるが無効化されていること。URL のある記事を選択すると 4 つとも有効になり、URL が空の
  記事を選択した場合はブラウザで開く／コピーの 2 つも非表示にはならず、無効化されたまま表示され
  続けること。ツールバーの位置と高さはこれらどの状態でも変わらないこと。
- 記事を選択した状態でリーダーのツールバーの既読／未読ボタン（ホバー時のツールチップは「未読に戻す」）を押すと、
  アイコンが primary 色の塗りの丸に変わり、ツールチップ／スクリーンリーダー用ラベルが「既読にする」になり、
  記事一覧の該当行に未読ドットが表示されること。もう一度押すと輪郭の丸に戻り、行は既読表示に戻ること。
  Android のスマホ幅でリーダーだけが表示されている状態でも確認する（ほかに画面上の変化がない状況）。
  スクリーンリーダーはボタンと一緒に状態（「未読」／「既読」）も読み上げること。iOS / macOS のネイティブ版では、
  キーボードやスワイプで記事を移動し、次の記事の読み込み中にボタンが前の記事の状態へちらつかないこと、
  移動直後にボタンを押すと直前の記事ではなく今表示中の記事が更新されることを確認する。
- アイテムの `<link>` が http(s) ではなく（例: `file:///etc/hosts`）、チャンネルの `<link>`（サイト URL）も
  同様のローカルのテスト用フィードを購読し、その記事を選択する: 記事行のコンテキストメニュー・リーダーの
  ツールバー・メニューバーの記事メニューのいずれでも「ブラウザーで開く」がグレーアウトし（⌘/Ctrl+Shift+O も
  何もしない）、「URL をコピー」は 3 か所とも有効のままであること。そのフィードを選択すると、フィード ▸
  サイトを開く とフィード行の「サイトを開く」はグレーアウトし、「サイト URL をコピー」は有効のままであること。
  SwiftUI 版の行メニュー・リーダーのツールバー・記事/フィードメニュー・サイドバーのメニューも同様に確認する。
- 一覧の最後の記事を選択して未読に戻し（⌘/Ctrl+Shift+U またはリーダーのボタン）、J を押す（記事一覧に
  フォーカスがある状態で ↓ も）: 何も起こらず、記事は未読のままであること。同様に最初の記事を選択して
  未読に戻し、K / ↑ を押しても未読のままであること（規則自体は `HomeViewModelTest` がカバーしている）。
- 記事を開いた状態でライト／ダークテーマ（および文字サイズ設定）を切り替えると、リーダーが
  即座に新しいテーマ／スケールで再描画されること（スクロールが先頭に戻るのは想定どおり）。
- （Windows）起動時にリーダーが正しいペイン位置に描画されること（空白／位置ズレした矩形が
  残らないこと）、ウインドウのどこをクリックしてもアプリがフリーズしないこと —— WebView2 の
  `dataDirectory` をデフォルトのままにした場合の Access Denied 失敗に対する回帰確認である
  （生成失敗の例外が uncaught のまま伝播し、ライブラリ自身の生成リトライタイマが止まらなくなる
  ことが、クリック時のフリーズの原因となる。[app-architecture.ja.md](app-architecture.ja.md) の
  「記事リーダー（ネイティブ WebView）」参照）。
  `WRYWEBVIEW_LOG=1` を付けて起動し、コンソールに `WebViewException` が出ないことを確認する。

ネイティブなコンテキストメニュー（`nativeContextMenu`。Windows/Linux では実際の `JPopupMenu`、macOS
では `java.awt.PopupMenu` によるもので、Compose 描画のポップアップではない）は Compose UI テストで
検証できないため、以下を目視確認する。ウィジェットはコンポジション時ではなく**初回の右クリック時**に
構築されるようになった（`LazyNativePopup`）ので、クリック自身の呼び出しスタックの中でネイティブピアの
生成が問題なく動くことを確かめられるのはこの目視確認だけである:

- フィード行・フォルダーヘッダー・記事行を右クリックすると、正しいアクションを持つネイティブメニューが
  表示されること。
- フィード行の「タグ」サブメニューで現在付与されているタグすべてにチェックが付いていること、
  「フォルダーへ移動」サブメニューでフィードの現在のフォルダーにチェックが付いていること。どちらも
  切り替えると即座にチェックが更新されること。
- フィード行（フォルダー配下・展開したタグ配下のどちらも）を右クリックすると「フィード URL を
  コピー」「サイト URL をコピー」「サイトを開く」が、両側に区切り線を挟んだひとまとまりとして
  （アプリケーションメニューバーの「フィード」メニューと同じ並び順で。後述）表示され、それぞれ
  意図どおりに動作すること。サイト URL が未取得のフィードでは後者2つが非表示ではなくグレーアウト
  （無効化）され、リフレッシュでサイト URL が取得された時点でメニューを開き直さなくても有効化される
  こと。
- フィード行メニューの区切り線は、各プラットフォームで実際のネイティブな区切り線として描画される
  こと（macOS はダッシュラベルの項目、Windows/Linux は `JPopupMenu.Separator`）— クリック可能な
  項目としては表示されないこと。タグの切り替えなどでメニューが再同期されてもメニュー自体が再構築
  されず、区切り線の位置が保たれること。
- 未選択の未読記事行を右クリックすると、その行が選択されて既読になり、メニューには（⌘/Ctrl+Shift+U が
  行う操作と同じく）「未読に戻す」が表示されること。それを選ぶと記事は未読のまま残る
  （未読ドットが戻り、消えない）こと。選択されたままの同じ行をもう一度右クリックすると「既読にする」が
  表示され、右クリックだけでは既読にならないこと。
- URL の無い記事行を右クリックしても「URL をコピー」「ブラウザーで開く」は非表示にならず、グレー
  アウト（無効化）表示されること。URL のある記事ではどちらも有効に表示されること。
- 記事行の右クリックメニューから記事の URL をコピーすると、⌘/Ctrl+Shift+C・メニューバー・ボタン自身と
  まったく同じように、リーダーのコピーボタンが約 1.5 秒 ✓ になること。右クリック前に選択されていなかった
  行でも同様であること（その行が選択されてから ✓ になる）。
- 記事の URL をコピーして ✓ が元に戻った後、ウィンドウを 3 ペインから 2 ペインに狭めても（または戻しても）
  ✓ が再表示されないこと。
- タグ行を右クリックすると「編集」「色を変更」「削除」が表示され、「色を変更」を選ぶとドット自身を
  タップした時と同じ場所に色ピッカーのポップオーバーが開く（クリックした位置ではなくドットの位置）
  こと。スウォッチを選ぶと即座に反映されること。
- フィード行のメニューで「フォルダーへ移動」（または「タグ」）サブメニューを開いたまま、別の端末で
  フォルダー（またはタグ）を並べ替え・追加・削除した結果がクラウド同期で取り込まれるのを待ってから項目を
  クリックすると、クリックしたラベルのフォルダーへ移動する（そのタグが切り替わる）こと。同期でその位置に
  ずれてきた別のフォルダー（タグ）にはならないこと。クリックは常に、開いているメニューが表示していた
  内容を実行する。
- 記事リーダーの WebView が表示された状態でこれらのメニューを開くと、メニューが WebView の背後ではなく
  前面に表示されること。
- （Linux）アプリ内テーマ（ライト↔ダーク）を再起動なしで切り替えた際、メニューバーと開いている
  ダイアログのボタン列は即座に再スタイルされ、切替後に新しく開いたコンテキストメニューも新テーマを
  反映すること。

（Android）`nativeContextMenu` の Android `actual` は長押しで開く Material 3 `DropdownMenu` で、
ジェスチャ方針そのものは `NativeMenuAndroidGestureTest.kt` の計装テスト（長押しで選択せずに開くこと、
短いタップやスクロール相当の移動では開かないこと。上記の `androidApp/src/androidTest/` を参照）で
カバーされている。それらのテストでは検証できない、実アプリ UI に対する end-to-end の確認は実機または
エミュレータで目視確認する:

- 記事行を長押しするとメニューが表示され、その記事が既読にならず、（Single/Dual レイアウトで）
  ペインも遷移しないこと——同じ行への単純なタップとは異なること。
- 記事行を押し下げたまま指を離さずゆっくり縦にドラッグすると、通常のドラッグとしてリストが
  スクロールし、メニューは開かず、行も選択されないこと。
- フィード行・フォルダーヘッダー・タグ行を長押しするとメニューが正しいアクションとともに表示され、
  長押しそのものの副作用として行の選択が変わらないこと。
- タグ行のカラードット、フォルダー／タグ行の展開シェブロン、インライン改名フィールドの「×」
  キャンセルアイコンを長押ししても、開くのはその行のコンテキストメニューだけであること——指を
  離しても色ピッカーが開いたり、展開状態がトグルしたり、編集中の内容が破棄されたりしないこと。
  これらを短くタップした場合は、メニューを開かずにそれぞれ自身の動作（ピッカーを開く／展開を
  トグルする／編集をキャンセルする）が従来どおり実行されること。タグ行のメニューから「色を変更」を
  選ぶと、ドット自身が開くのと同じ色ピッカーが開き、スウォッチを選ぶと即座に反映されること。

（Android、狭いレイアウト）検索 —— `KeryxSearchBarAndroidTest.kt` が `KeryxExpandedSearchBar` の
セマンティクス・テキスト入力・フォントスケールの挙動を単独で検証している（上記の
`androidApp/src/androidTest/` を参照）。ナビゲーションの一連の流れは実機またはエミュレータで
目視確認する。検索は記事フィルタ（`core/ArticleFilter.kt` に `Search` というケースは存在しない）
から独立しており、いま選択中のフィード/フォルダ/タグ/スター付き/すべての選択を置き換えるのではなく
絞り込むだけなので、検索を終えたときに復元すべきスナップショットは存在しない——以下の確認項目は
その点に焦点を当てている。

- 起動時、保存されたペインが `HomePane.ArticleDetail` の場合は記事一覧に着地し、最後に読んでいた
  記事には戻らないこと —— `initialPaneFor` のクランプの確認。保存されたペインが
  `HomePane.FeedList`（フィード一覧がドロワーになる以前のバージョンから残っているもの）でも、
  今では独立した画面ではなく記事一覧として復元されること。
- 記事一覧自身の検索アイコンをタップすると、バーがキーボードを上げた状態で開き、入力欄に
  フォーカスがあること。フィード一覧/ドロワーには、狭いレイアウトでは検索の入口が無いこと
  （`PaneLayout.Triple` では `FeedListPane` 自体に恒久的な検索欄がある）。
- 2文字以上入力すると、同じ画面の入力欄の下に結果が表示されること —— ペイン移動は不要。
  ちょうど1文字だけ入力した場合は、下地のリストや「該当なし」ではなく「2文字以上の語句を
  入力してください」というヒントが出ること。
- キーボードを表示したまま、結果リストを最後の項目までスクロールでき、キーボードに隠れないこと。
- 結果を開いてから戻ると、クエリと結果が残ったままバーに戻ること（キーボードは自動で
  再表示されない）。
- 他のフィード/タグ/フォルダーを表示している記事一覧から、その記事一覧自身の検索アイコンをタップし、
  クエリを入力してから戻ると、**同じ記事一覧**に戻り、その同じフィード/タグ/フォルダの選択が
  そのまま残っていること（何も置き換えられていないため）——`homeBackAction` の `CloseSearchBar`。
  検索アイコンはスタックを進めない。
- 特定の1フィード（またはフォルダ・タグ）を選択した状態で検索すると、そのスコープ内の記事だけが
  マッチすること —— 別のフィードでマッチするはずの記事は出てこない。検索前後どちらのタイミングでも
  「すべてのフィード」に切り替えれば全体を検索できること。
- 「すべてのフィード」以外のスコープで検索して該当が0件だった場合、「すべてのフィードから探すには
  『すべてのフィード』を選んでください」という2行目の案内が出ること。「すべてのフィード」自体で
  検索して0件の場合はその案内が出ないこと。
- クエリを（「×」ボタンやバックスペースで）消すと、戻る操作なしに、その場で下地のフィルタ自身の
  一覧が同じスクロール位置のまま再表示されること。
- セッションの途中でタブレット幅の横向き（`PaneLayout.Dual`）に回転しても、読んでいた内容から
  弾き出されないこと。何も待っていない状態で記事一覧から戻る操作をすると、何も起きずに
  無視されるのではなくアプリが終了すること —— `Dual` は常に同じ2ペインを表示するため、以前あった
  「何もしない深さ遷移」はもう無く、記事一覧自身のケースだけが残っている（下記「フィード一覧
  ナビゲーションドロワー」参照）。`Dual` で検索バーを開いて戻る操作をすると、どの深さでも
  スマートフォン幅と同様にバーが閉じられること。
- `PaneLayout.Triple` に達するほど広いタブレット幅の横向きでは、レイアウトがデスクトップと完全に
  一致すること —— 検索欄はフィード一覧のサイドバーに戻り、記事一覧に検索バーは表示されない。
  この幅では戻る操作がすべての深さで無効のままであること（デスクトップと同様）。クエリが空のまま
  この幅に戻したとき、バーが勝手に開いたままにならないこと。
- 記事一覧の途中から記事を開いて戻ると、同じスクロール位置に、**スクロールアニメーション無しで**
  戻ること —— ペインが実際にアンマウントされるスマートフォン幅でも、`PaneLayout.Dual` がどの深さでも
  記事一覧をアンマウントしないタブレット幅の横向きでも同様。検索結果の一覧についても同じであること。
- 記事を開いた状態で通知の「フィードを表示」から別のフィードに移り、そのあと戻ると、そのフィードの
  一覧が**先頭**から表示されること（前のフィードのスクロール位置ではないこと）。
- 記事一覧を下にスクロールした状態で検索アイコンからバーを開き、クエリを入力してから何も選ばずに
  閉じると、先頭にではなく下地の一覧が同じスクロール位置のまま戻ること。すべての `PaneLayout` で
  確認すること（`ArticleListPane` はフィルタ自身の一覧と検索結果を独立した2つのスクロール状態で
  保持するため、デスクトップの `Triple` を含め狭いレイアウト限定ではない）。
- 「未読のみ」を ON にした状態で未読記事を選択し（閲覧中は既読表示のまま一覧に残る）、それを検索して
  何も選ばずにバーを閉じる — その記事が下地の一覧から消えずに残っており、既読表示のままであること。
  選択状態や記事詳細ペインにも、バーの開閉自体による影響が一切無いこと。
- 検索結果内の記事（事前に選択していたものとは別の記事）を、その行から未読に戻してからバーを閉じる
  — 下地の一覧にもその記事が含まれる場合、そちらでも未読として表示され、既読表示に戻らないこと。
- ある記事を選択した状態（＝「未読のみ」下で既読ピン留めされている状態）で、他端末がその同じ記事の
  「未読にする」を同期してくると、フィルタの切り替えやアプリ再起動なしに、リアクティブに未読表示へ
  切り替わること。Starred フィルタを閲覧中に記事をスター解除した直後、他端末からの再スターの同期が
  届いた場合も同様に、スター表示へリアクティブに切り替わること。

（Android）フィード一覧ナビゲーションドロワー —— `HomeDrawerTest.kt` がドロワー自体の配線
（選択で閉じること、`LocalRowSelectionVisible`、検索欄が無いこと）をデスクトップの Compose UI
テストでカバーしている。カバーできないのは、実際のタッチ入力・実物の WebView・実際のシステム
バーインセットである。実機またはエミュレータで確認する:

- **★ 最優先 — `PaneLayout.Dual` でのリーダーの `WebView` との重なり順。** `Dual` の範囲に幅を
  強制する（7〜8インチのタブレットエミュレータ、または `adb shell wm size 1600x1000 && adb shell
  wm density 240`）。記事を選択して本文が実際に描画される状態にし、ハンバーガーボタンから
  ドロワーを開く。オンデバイスの GPU オーバードロー表示ではなく**スクリーンショット**で判定する:
  シートが WebView 領域に目に見えて重なっているか、scrim がそれを暗くしているか、そして——
  ドロワーを開いたまま WebView 領域をタップして——scrim がタップを吸収してドロワーを閉じるか
  （描画順とヒットテスト順が食い違う場合があるため、上の2点とは別に確認する）。API 33 と 34+ の
  両方で繰り返す（predictive back が異なるため）。`PaneLayout.Single` はドロワーとリーダーを
  同時に表示しないため、このリスクは `Dual` 限定であること自体も、記録のために確認する。
  `ui-guidelines` スキル自身の注記（`Popup` と WebView に関する既存の2つの記述が未解決のまま
  矛盾している）と、ドロワーが負けた場合のフォールバック（`setNativeWebViewVisible` の Android
  `actual`。現在は no-op）を参照。
- Single: 記事一覧からの戻る操作はアプリを終了する（フィード一覧が再度開くことはない）。記事詳細
  からの戻る操作は記事一覧に戻る。ドロワーを開いた状態での戻る操作はドロワーを閉じるだけである。
- Dual: 記事を開いた状態での戻る操作はアプリを終了する（記事一覧は隣に表示されたままで、それ以上
  戻る先が無いため）。
- Dual: 記事間のスワイプナビゲーションが縦向き・横向きどちらでも機能すること。リーダーが画面上に
  ある間はエッジスワイプでドロワーが開かないこと（`gesturesEnabled`）——ハンバーガーボタンでのみ
  開くこと。
- ドロワー内: ドラッグ＆ドロップの並べ替え（オートスクロールを含む）、長押しコンテキストメニュー、
  インライン改名（IME）、ドロワーを開いている間は現在選択中のフィード/フォルダー/タグの
  ハイライトが残ること。
- `PaneLayout.Triple`（タブレット横向き）で、フィードを選択してから記事を選択したとき、フィード
  リスト側の選択ハイライトが最初と同じ `secondaryContainer` の濃さのまま残り、記事一覧にフォーカスが
  移った瞬間に薄くならないこと（`ListRowChrome.android.kt` の `rowSelectionColors()` は desktop の
  ペインフォーカスによる濃淡差を意図的に持たない — Android の選択色はフォーカスの有無で変わら
  ない）。ライト・ダーク両テーマで確認する。
- 物理キーボードを接続した状態（エミュレータの Extended Controls、または実機に Bluetooth
  キーボードを接続）: 矢印キーを押すと `LocalKeyboardEngaged` がラッチされ、キーボードフォーカスを
  持つペインの選択行に `secondary` のキーボードフォーカス輪郭（`listRowOutline`、`ListRowSelection.kt`）
  が表示されること——*背景色*は上のブレット同様、フォーカスの有無で変わらない。`PaneLayout.Triple`
  （矢印キーでフィード一覧⇔記事一覧のペイン間を輪郭が移動すること）と、より狭いレイアウトの
  ドロワー内（↑/↓ でドロワーを閉じずにフィード選択が動くこと、→ でドロワーが閉じること）の
  両方で確認する。キーボードを一度も接続していない（タッチのみの）場合、輪郭は一切表示されない
  こと。
- 狭いレイアウトでドロワーを開いたまま `PaneLayout.Triple` へ回転させる: フィード一覧ペインと
  記事一覧ペインの両方に同時にキーボードフォーカス輪郭が表示されないこと。`PaneLayout.Dual` でも
  （回転ではなく）ハンバーガーボタンでドロワーを開いて同じことを確認する——これはまさに
  `keyboardPaneFor`（`HomePaneLayout.kt`）が構造的に不可能にしているケースであり、ドロワーが
  開いている間は隣の記事一覧ではなく、開いているドロワーの `FeedListPane` だけが輪郭を表示する
  はずである。
- Dual: 記事の行をタップしたあと、物理キーボードで ↑/↓ を押す——選択がタップした記事から
  そのまま動き続けること（止まって動かなくならないこと）。（回帰確認: `PaneLayout.Dual` で記事を
  選択すると `focusedPane` が黙って `HomePane.ArticleDetail` に進んでしまい、リーダー側には
  それに対応する画面変化が何も無いというバグの確認——`ArticleListPane` 自身の
  `onSelectionAdvance` の KDoc を参照）。
- Triple: サイドバーの検索欄をタップしてフォーカスし、その状態で記事の行か
  フィードの行をタップする。検索欄はフォーカスを失う（枠線の色が戻り、ソフトキーボードが
  出ていた場合は閉じる）必要があり、続けて ↑/↓ を押すと**1回目**でタップしたペインの選択が
  動く必要がある（2回目ではない）。（回帰確認: タップしても検索欄が実際の Compose フォーカスを
  保持し続け、最初の矢印キー押下がそのフォーカスの付け替えに静かに吸収されて選択が動かない
  というバグの確認）。
- Triple: 「すべてのフィード」をタップし、物理キーボードで ↓ を2回押す——選択は「スター付き」に
  移り、「すべてのフィード」にはその後も灰色の背景が残らないこと。（回帰確認: 上と同じバグの
  一部で、残っていた灰色は Android 自身の M3 リップルが、実際の Compose フォーカスを持って
  しまった行にフォーカス状態レイヤーを描いていたものだった——`ListRowChrome.kt` の
  `listRowClickable` は今や `Modifier.focusProperties { canFocus = false }` でこれを無効化して
  おり、どの行ももう実フォーカスを持てない）。
- `PaneLayout.Triple`（タブレット横向き）で、フィードを選択してから記事を選択したとき、
  フィード一覧側の選択ハイライトと記事一覧側の選択ハイライトが**同じ角丸長方形の形状**
  （`listRowShape` の `LocalFeedListInDrawer` による分岐）になること——フィード一覧側だけ
  ピルになっていないこと。フィード/フォルダー行のドロップ先枠線とキーボードフォーカス輪郭も
  同じ角丸形状をなぞることを確認する。その後、端末を狭い幅へ回転させてフィード一覧を
  ドロワーにすると、**同じフィード行がピルに戻る**こと。
- ドロワーのヘッダーに「Keryx」、フッターに設定を開く「設定」行が表示されること。フィードが多い
  場合もフッターは固定されスクロールで流れないこと。
- edge-to-edge: scrim がステータスバー・ナビゲーションバーまで届くこと。どのペインのツールバーや
  一覧の下端もシステムバーで欠けないこと。
- ドロワーを開いたまま同期エラーを発生させる: Snackbar はそれでもドロワーより手前に表示されること。
- Single ⇄ Dual ⇄ Triple を回転で往復しても、スクロール位置と読んでいた記事が保たれること。
- **フィードが1件も無い状態**: アプリのデータを消去し、セットアップを「ローカルのみ」で完了する
  —— Home はドロワーが開いた状態で表示され、記事一覧には「フィードを追加」ボタン付きの空状態
  メッセージが出ること。フィードを1件追加して再起動するとドロワーは閉じていること。クラウド
  連携を接続してセットアップを完了した場合は、最初の同期でフィードが届く前であってもドロワーは
  自動的に開かないこと。アプリ実行中に最後のフィードを削除しても、ドロワーは自動では開かないこと。

**表示スケール**。上記の確認はすべて、**100% 以外の表示スケール**でも実施すること。特に Windows では
200%、続いて 150% で行う。JDK の AWT メニューピアは Java のユーザー空間とデバイスピクセルの変換を
一切行わないため、これらの設定ではメニューがカーソルから外れた位置に開き、行のラベルが重なって
描画される一方、100% では完璧に見える（`1 / scale` が 1 のままのため）。100% スケールでの上記の
確認だけではこれを検出できない。Windows の 設定 → システム → ディスプレイ → 拡大縮小 で変更し、
AWT に読み直させるためアプリを再起動すること。各メニューについて**カーソル位置に開くこと**と、
ラベルが一切重ならないことを確認する。後述のトレイメニューについても同様に確認する。

トレイメニューも Compose の手が届かないネイティブウィジェットである（Windows は `WindowsTray` が
駆動する `JPopupMenu`、macOS は `MacTray` 経由の `java.awt.PopupMenu`、Linux SNI は
`com.canonical.dbusmenu`）ため、手動で確認する:

- トレイアイコンを右クリックするとメニューが**カーソル位置**に、タスクバーの上に収まって開くこと。
  画面端に張り付いたり見切れたりしないこと。通知領域に直接表示されているアイコンと、オーバーフロー
  （隠れているアイコン）の中のアイコンの両方で確認する —— 画面右端からの距離が大きく異なるためである。
  `WindowsTray` のメニューも同じ `JPopupMenu` ピアであるため、これは上記と同じ AWT デバイスピクセル
  バグに対する回帰確認である。スケールの異なるモニタが複数ある場合は、それぞれで確認すること。
- トレイアイコンを右クリックするとメニューが開き、表示／非表示の項目がウィンドウの現在の可視状態を
  反映していること。両方の項目が意図どおりに動作すること。
- 開いているトレイメニューの外側をクリックすると閉じること。ウィンドウが残らず、タスクバーや Alt+Tab
  にも項目が現れないこと。
- （Windows）トレイアイコンのダブルクリックと、新着記事通知のクリックが、いずれも
  `onTrayAction` に届くこと。すなわち `shouldHideOnTrayAction` に従ってウィンドウを表示／非表示に
  すること。
- （Windows）新着記事通知が引き続き表示され、アイコンの未読バッジも更新されること。

OPML のファイルダイアログは実際の OS ウインドウ（macOS は `NSSavePanel`、Windows は
`GetOpenFileName`、Linux は `JFileChooser` の `JDialog`）であり Compose UI テストでは駆動できないため、
手動で確認する。この分岐が存在する理由そのものである Linux は、**パッケージ版**
（`createDistributable` → `bin/Keryx`）で、Plasma **X11**・Plasma **Wayland**（XWayland）・GNOME の
各セッションで確認すること:

- **先に記事を選択**して記事リーダーの WebKitGTK WebView をプロセス内で生かした状態にしてから
  （旧 AWT の `GtkFileDialogPeer` が SIGSEGV を起こした条件——[app-architecture.ja.md](app-architecture.ja.md)
  の「ネイティブファイルダイアログ（プラットフォーム分岐）」参照）Settings ▸ データ管理 ▸
  OPML をインポート。GTK ではなく Swing のチューザが開き、アプリはクラッシュせず、選んだファイルが
  取り込まれる。OPML をエクスポートも同様。`<appDataDir>/logs/keryx.0.log` に何も出ず、ランチャーの隣に
  `hs_err_pid*.log` が生成されない。
- チューザが記事リーダーの WebView の**手前**に描画され、背後に隠れないこと。
- インポート: 「OPML ファイル」フィルタ選択時は `.opml`/`.xml` のみが一覧に出る。チューザ自身の
  「すべてのファイル」フィルタに切り替えると全件表示される。フォルダーをダブルクリックして中に入れる（ディレクトリを弾く
  フィルタだと操作不能になる）。
- エクスポート: 初期名は `keryx.opml`。既存のファイルを選ぶと「置き換える」／「キャンセル」の
  「上書きの確認」が出て、「キャンセル」でチューザに戻る（エクスポート自体は中断しない）。「置き換える」で
  上書きされる。新規のファイル名なら確認なしで保存される。
- ロケールを日本語にした状態（`JAVA_TOOL_OPTIONS="-Duser.language=ja -Duser.country=JP"`、または
  OS の表示言語）で、チューザの文言（「開く」「キャンセル」「ファイル名」…）がパッケージ版で**日本語**に
  なっていること——これが `composeApp/build.gradle.kts` のモジュール一覧にある `jdk.localedata` の
  役割であり、英語で表示される場合はまずそのモジュール一覧を確認する。
- インポート/エクスポートを 3 つの経路すべてから起動する——(1) Settings のボタン、(2) ウインドウ内
  メニューバーの File ▸、(3) 内蔵バーを隠した状態の KDE Global Menu の File ▸。(2) と (3) はまず
  設定 ▸ データを開く（`OpmlTransferController` の保留中の要求）。どの場合もチューザが Settings の
  **手前**に出て背後に隠れず、スピナーと結果テキストがデータタブのボタンに出ること。実行中は
  File ▸ インポート/エクスポートが無効になること。
- File ▸ からインポートを始め、実行中に設定を閉じ、終わった後に設定 ▸ データを開き直す: 結果テキストが
  1 回だけ表示され、タブを切り替えて戻っても（後で設定を開き直しても）古い結果は出ないこと。
- 再起動せずにアプリ内テーマをライト⇔ダークで切り替えてからチューザを開き直すと、新しい FlatLaf
  テーマで描画される。
- 大きな OPML のインポート中もアプリが応答し続ける——インポートボタンのスピナーが回り続け、
  フィード/記事ペインもスクロールできる（OPML のドキュメント構築/書き込み/取り込み処理が EDT の外で
  動いていることの確認）。

macOS と Windows は `java.awt.FileDialog` を使い、開いた元のウインドウを親として EDT から表示する
ため、こちらも確認する:

- パネル/ダイアログが**開いた元のウインドウの中央**に出る（Settings のボタンから開いた場合は
  Settings の上）こと、かつ表示中も背後の Compose ウインドウが**再描画され続ける**こと
  （バックグラウンドスレッドではなく EDT 自身のセカンダリイベントループから表示していることの確認）。
- macOS: インポートで拡張子フィルタが OPML 以外のファイルを隠すこと、既存ファイルへの保存でシステム
  純正の置換確認が出ること。
- Windows: インポート/エクスポートが完了すること。インポートで拡張子フィルタが OPML 以外のファイルを
  隠さないのは想定どおりで、不具合ではない（Windows のネイティブダイアログでは AWT の `FilenameFilter`
  が効かない）。

ダイアログのサイズ自動調整（`DialogWindow` の OS ウィンドウ挙動）は自動テストできないため、以下を
目視確認する:

- 設定 / About / フィード追加 / フィード名変更 を**それぞれ 10 回連続で開いて**、毎回内容全体が
  **最初に見えるフレームの時点で**正しいサイズかつ最終位置で表示されること。内容が一度どこかに出てから
  別の位置へ飛ばないこと（典型的には、240pt のプレースホルダーと実サイズ高さの差の半分だけ上へ飛ぶ）
  —— フィットが確定するまでウィンドウは不可視のまま保持される。
  240pt 相当の低いウィンドウ・~80x28 の極小ウィンドウ・末尾のタブが切れる狭いウィンドウが
  一度も出ないこと。ここで守っているレースは約 7/10 の確率で再現していたので、反復することが要点。
- 同じ 10 回で、ダイアログが**最初から中央に**出ること。一瞬でも画面左上に出てから中央へ飛ばないこと。
  それは AWT が新規 `Window` に与える既定位置そのもので、フィット後のサイズが位置より先に
  ネイティブウィンドウへ届くと見える。
- 同じ 10 回を**ダークモード**でも行い、明るい矩形や明るいトーンの帯が 1 フレームも出ないこと ——
  カードの縁まわりにも、下部のネイティブボタン行のまわりにも出ないこと（ネイティブウィンドウ背景と
  全面塗りの両方がダイアログ自身のコンテナ色で塗られるので、カードとトーンが違う箇所は
  無いはず）。
- 「フィット完了まで不可視」のゲートが**体感できてはいけない**: クリックしてから何も表示されない
  空白時間なく、即座にダイアログが出ること。目に見えて遅い場合は、500ms の
  `DIALOG_PRESENT_FALLBACK_MS` 安全網で表示された可能性を疑い、後述の `Dialog stayed at …`
  警告をログで確認する。
- **オートフォーカスが維持されていること**: テキスト入力系ダイアログ（フィード / フォルダー / タグの
  名前変更、フィード追加）で、表示された瞬間にカーソルがテキストフィールドにあり、直後の打鍵が
  そこに入ること。可視化の遅延で最も壊れやすい箇所なので、毎回確認する。
- 名前変更ダイアログで連続入力して supporting text を出入りさせても、ガタつかず、ネイティブボタン行が
  打鍵ごとにちらついたり再レイアウトされたりしないこと（ボタンの*ラベル*が変わったときだけ
  `revalidate()` し、確定ボタンの有効/無効の切り替えでは呼ばれない）。
- 設定でタブを何度も往復すること（最も高い「一般」と最も低い「通知」の間も含めて）。
  **ウインドウが一切リサイズされない**こと —— どのタブでも高さが同じで、どの辺も動かず、タブの
  ラベルやカードがウインドウ内でずれたフレームが出てから戻る、という見え方もしないこと。
  タブ内容領域を固定高にしているのはまさにこれを起こさないためで、ここでリサイズが復活していたら
  タブごとの高さ追従が再導入されたことを意味する——リサイズ直後にレイアウトパスを強制する
  （`window.validate()`/`renderImmediately()`）という「素直な修正」で直そうとしないこと: Metal では
  それが transient だったちらつきを恒久的な Δ 分のオフセットに変える（実際の修正は
  `ui/common/KeryxDialogs.desktop.kt` の固定高 `KERYX_TAB_DIALOG_CONTENT_HEIGHT`）。
- 設定の最も高いタブ: 文字サイズ「標準」（1.0）で「一般」タブの内容が**スクロールなしで収まる**こと。
  スクロールする場合は `KERYX_TAB_DIALOG_CONTENT_HEIGHT` の引き上げが必要（見た目の問題であり
  正しさの不具合ではない）。「大」「特大」では高いタブがスクロールするのは想定どおり。
- 実行中にテーマをライト↔ダーク切り替えてから各ダイアログを開き直すと、Compose 側のカードだけでなく
  **ネイティブ**ウィンドウ背景も追従していること（ネイティブボタン行の背後・周囲や余剰領域のトーンで
  確認できる）。
- ダイアログを中央から動かした後に内容を変える（フィード追加の URL → 候補一覧）と、アラート系は
  内容変更にあわせて再センタリングされ（想定どおり）、設定ダイアログは動かした位置に留まること。
  この拡大は**表示済み**ダイアログのリサイズなので、リサイズが見えること自体は仕様どおり。
  してはいけないのは、新たに露出した領域やネイティブボタン行まわりの帯が整定中に明るく光ることで、
  特にダークモードで確認する。
- スケールファクタの異なるマルチモニタ環境（例: macOS Retina + 外部 1x ディスプレイ）で、
  メインウィンドウを各画面に置いた状態で両ダイアログを開き、また開いたダイアログを画面境界を
  またいで移動させる。どちらでも正しいサイズであること — フィットは測定値を*ダイアログ自身*の
  density で変換しており、オーナーウィンドウの density ではない。
- 設定を開いた直後にトレイへ最小化（またはメインウィンドウを完全に隠す）してから復帰しても、
  ダイアログが正しいサイズのままであること。フィットはダイアログのフレームクロック（何も描画されない
  間はフレームを配らない）に依存しない。
- 上記を通して、サイズの振動や CPU の張り付きが無く、`<appDataDir>/logs/keryx.0.log`
  （macOS: `~/Library/Application Support/Keryx/logs/`）に
  `Dialog stayed at … after … attempts to fit …` の警告が出ていないこと。
- （Linux、Plasma の **X11** と **Wayland** 両方）上記を再確認し、既存2件のダイアログ不具合が
  回帰していないこと: モードレスダイアログ（設定 / About）が正しいサイズで開き、その後 1 秒ほどかけて
  幅がじりじり縮んでいくことが無いこと。
- フィード追加で、複数のフィードリンクを持つ HTML ページの URL を入力 → 確認すると、**ダイアログが
  広がって候補一覧（チェックボックス）が表示される**こと。URL を編集し直すと縮むこと。入力→候補の
  遷移で震え・ちらつきが無いこと。
- 候補一覧の「すべて選択／すべて解除」トグルと選択件数表示、選択 0 件で「購読する」が無効・選択後に
  有効、購読ボタンが候補リストの下に常に見えること。ボタンのラベルが確認↔購読するで切り替わり、
  Enter で送信できること。
- 単一フィードの URL 入力時にタイトルと「記事 N 件」が表示され購読できること。
- macOS のマージ済みタイトルバー／信号機の余白、Windows/Linux の装飾高さが、広がった状態でも崩れないこと。

Dock/タスクバーのアイコン（`Taskbar` / Cocoa activation policy のネイティブ経路）は自動テストできないため、
以下を目視確認する。macOS は `./gradlew :composeApp:createDistributable` の `Keryx.app` と
`./gradlew :composeApp:run` の両方で確認する:

- 起動時、Dock にブランド Keryx アイコン（未読があればバッジ）が表示されること。
- （macOS）トレイに収納 → トレイトグルで復元したとき、Dock アイコンがブランドのまま（ターミナル/JVM 風
  アイコンに変わらない）こと。復元時に既定アイコンが一瞬ちらつく/残る場合は、
  `main.kt` の `applyBrandedDockIcon` 再適用前に短い `delay` を挟む。
- （macOS）実行中に再起動（二重起動アクティベーション）で復元したとき、Dock アイコンがブランドのままの
  こと。
- 未読 > 0 の状態で hide/restore を繰り返してもバッジが保たれること。
- Windows/Linux でタスクバーのアイコン/未読オーバーレイに退行が無いこと。

（macOS）`MacTray` は通知クリックの処理を自前では一切持たない（削除済み——理由は known-issues.md の
「macOS: 通知バナーをクリックしてもトレイに収納中のウインドウが復元されない」を参照: これは一度も
機能しておらず、カバーしているように見えていたケースはすべて、アプリのコードとは無関係な、可視状態の
アプリに対する macOS 自身の既定のクリックでアクティベートする挙動だったことが判明した）。したがって
macOS では通知バナーのクリックはアプリ側でテストされる挙動ではまったくない。手動で確認するのは
*OS の既定動作*が今も成立しているかどうかだけである——新着記事の通知を発生させ（例: 未読記事がある
状態での手動更新）、ウィンドウが次の各状態にあるときにそれをクリックする:

- 同じ Space の他のウィンドウの後ろにある → ウィンドウが前面に来てフォーカスを得る（OS の既定動作で、
  アプリのコードではない）。
- **トレイに収納（非表示）されている → ウィンドウは復元されない——既知の未修正の制限であり、
  追いかけるべき退行ではない。** トレイ収納状態からの復元は、通常のトレイアイコンクリックか、
  アプリの再起動（シングルインスタンス転送）では引き続き機能する——代わりにこの2つが機能することを
  確認する。
- 別の Space にいる → macOS はその Space に切り替えてウィンドウを前面に出す（OS の既定動作。テスト対象
  の OS バージョンでも成立することを確認する）。
- トレイアイコン自体への単純なクリックが、ウィンドウが表示中かつフォーカス中のときだけ隠し、それ以外
  （表示中だが別のアプリがアクティブ、最小化中、トレイに収納中）では前面に出すことも確認する——Windows と
  同じ `shouldHideOnTrayAction` の規則で、通知によるバイアスは無い。

（Linux、SNI ホストあり——KDE/GNOME）通知本体のクリック（`LinuxNotifier` の `"default"` アクション。
`SniConnection.notificationActionInvoked` 経由で届き `LinuxNotifier.consumeIfOwn` でフィルタされる）
も自動テストできないため、手動で確認する——上記 macOS のリストと同じウィンドウ状態のケース
（他のウィンドウの後ろ、トレイに収納、別のワークスペース）に加えて:

- **重要な回帰チェック**: Keryx 実行中に*別の*アプリケーション（チャットクライアントやメールクライアント
  など）から通知を発生させてクリックする——Keryx のウィンドウは前面に**来てはならない**。これは
  `PendingNotificationIds`／`consumeIfOwn` による id フィルタリングの確認である——`ActionInvoked` の
  D-Bus シグナルは送信元で絞り込まれないため、正しいフィルタリングが無ければ、どのアプリケーションの
  通知クリックでも誤って Keryx がアクティベートされてしまう。
- トレイアイコン自体への単純なクリックが、macOS と同様に、表示中かつフォーカス中のときだけ
  ウィンドウを隠し、それ以外では前面に出すことも確認する（SNI アイコンの
  `Activate`／`SecondaryActivate` 経路は `ActionInvoked` とは無関係だが、上記と合わせて再確認する
  価値がある）。
- 通知デーモンが存在しない場合、またはデーモンが `"default"` アクションキーを尊重しない場合でも、
  通知はクラッシュせず（ベストエフォートで）表示され続けること——クリックしても何も起きないだけである
  こと。

（Windows、および SNI ホストの無い Linux——Compose の `Tray()` フォールバック）この経路はトレイ
アイコンのクリックと通知バルーンのクリックの両方を同じ `onAction` フック（`KeryxTray` の
`onTrayAction`。`tray/TrayActionPolicy.kt` の `shouldHideOnTrayAction` が判定する——フォーカスを
考慮した「表示中かつフォーカスありなら隠す、それ以外は前面に出す」というヒューリスティックで、
通知送信後 `TRAY_ACTION_NOTIFICATION_RECENCY_MS`（5秒）はバイアスがかかり、ウィンドウが既に表示・
フォーカスされている状態でバルーンのクリックが来ても、隠すのではなくアクティベートする——詳細は
`shouldHideOnTrayAction` の KDoc と `main.kt` の配線を参照）に流し込むため、手動で確認する:

- ウィンドウが表示・フォーカスされている状態で、**新着記事通知から5秒以上経過後**にトレイアイコンを
  クリック → ウィンドウが隠れること。
- ウィンドウが既に表示・フォーカスされている状態で新着記事通知を発生させ、**5秒以内**にトレイアイコン
  （またはデーモンがバルーンに対して `onAction` を発火するならバルーン自体）をクリック → 隠れるのでは
  なくウィンドウが表示されたままフォーカスを得ること。5秒経過を待ってから再度アイコンをクリック →
  通常どおり隠れること。（これでカバーされない残存ギャップ: その5秒枠の中に本物のアイコンクリックが
  たまたま来た場合も、隠すのではなくアクティベートしてしまう——許容された、限定的なトレードオフ。）
- ウィンドウが表示されているが*フォーカスされていない*状態（別のアプリをクリックする、または別の
  ウィンドウの後ろに移動させたうえで新着記事通知を発生させてクリックする——あるいはフォーカスの無い
  状態でトレイアイコン自体をクリックする）→ 隠れるのではなくウィンドウが前面に来てフォーカスを得る
  こと。
- ウィンドウがトレイに収納（非表示）されている状態で、トレイアイコンまたは通知をクリック →
  ウィンドウが復元されて前面に来ること。
- 「表示」/「非表示」のトレイメニュー項目はフォーカスを見ない（Windows ではトレイメニューを開くこと
  自体でウィンドウからフォーカスが外れるため）: ウィンドウが表示中なら「非表示」で隠し、それ以外では
  「表示」になること（`trayWindowShown`）。

**最小化したウィンドウ（macOS・Windows・Linux SNI・AWT フォールバックの全トレイ）。** ウィンドウを
（トレイに収納するのではなく）最小化してから:

- トレイメニューを開く → 項目が「非表示」ではなく「表示」になっていること。選ぶと、最小化のままに
  なったり隠れたりせず、最小化が解除されて前面に出てフォーカスを得ること——2 回目の起動と同じ
  `activationRequests` の経路である。
- もう一度最小化してトレイアイコンをクリックする（macOS／SNI は左クリック、Windows はダブルクリック）→
  同様に復元されてフォーカスを得ること。隠れないこと。
- ウィンドウを元に戻してからトレイメニューを開く → 再び「非表示」になっていること。

- トレイアイコンのアセットは描画のされ方で決まる。macOS と SNI ホストのある Linux は白グリフ + 黒フチ
  （`tray_icon_outlined.png`。透過が効き 22px 以上で描かれる前提）。Windows の通知領域と Linux の AWT
  フォールバックはフルカラー（`tray_icon.png`。Windows は 16px でティントもせず、AWT フォールバックは
  アイコンの背後に不透明な白い箱を描くため）。未読 > 0 でどちらにも赤ドットが乗ること。各プラット
  フォームで確認する:
  - （Windows）**ライト**タスクバーでもダークでもはっきり読めること。outlined が白飛びするのは
    ライトテーマなので、そちらが確認の要。
  - （Linux・SNI ホスト無し）AWT が描く白い箱の中でフルカラーのグリフが判別できること。
  - （macOS / SNI ホストのある Linux）従来どおり outlined で、明暗どちらの背景でも判別できること。

Linux の SNI トレイは自動テスト不可のため、KDE Plasma セッションで以下を確認する（間違えやすい順）。

- 22px / 24px、明パネル・暗パネル、2x スケーリングで**白い四角の中に描画されない**こと。
  不適切なサイズが選ばれる場合は `SNI_ICON_SIZES` を絞る。
- `./gradlew :composeApp:createDistributable` でパッケージし、
  `build/compose/binaries/main/app/Keryx/bin/Keryx` を起動して確認する。jlink モジュール欠落
  （`jdk.security.auth`）はここでしか露見せず、`run` では検出できない。
- 左クリックで、表示中かつフォーカス中のウィンドウは隠れ、それ以外では前面に出ること（`ItemIsMenu = false` 依存。メニューが開くならプロパティが誤り）。
- 右クリックでメニューが正しい文言で出て、ウィンドウをトグルした後にメニューを開き直さずに
  表示/非表示ラベルが反転すること（`AboutToShow` + `ItemsPropertiesUpdated` の確認）。
- 未読ドットが即時に出入りすること（`NewIcon` がホストに届いている）。
- `systemctl --user restart plasma-plasmashell` の後、Keryx を再起動せずアイコンが復帰すること。
- バックグラウンド更新でアプリアイコン付きのデスクトップ通知が出ること。
- 通知が閉じられた理由に関わらず（クリック・破棄・自動消滅のいずれでも）その通知の id が破棄される
  こと — 複数の通知を発生させ、一部はクリックせずに破棄・自動消滅させたうえで、その後のクリックでの
  前面化動作に支障が出ないことを確認する（PendingNotificationIds に件数を可視化する手段がないため、
  間接的な確認になる）。
- AppIndicator 拡張**あり**の GNOME で、上記の表示/非表示ラベル確認を改めて行うこと ——
  **これは Plasma では代用できない確認項目**である。GNOME の dbusmenu クライアントは
  `label`／`enabled` を `GetLayout` で自発的に再取得しない。変化には `ItemsPropertiesUpdated` でしか
  気づかず、メニューが閉じている間に届いた通知は退避され、メニューを開き直した際に
  `GetGroupProperties` で全項目を読み直して初めて反映される。ウィンドウのトグルを連続で何度も行い、
  毎回ラベルが追随することを確認する（壊れている場合、ラベルは最初の値のまま固まる）。
  アプリ内アップデート項目についても同様に、設定からダウンロードを開始し、トレイの項目の
  ラベル／enabled が「アップデートをダウンロード…」→「ダウンロード中… N%」→「再起動してアップデート…」
  と実際に遷移し、固まったままにならないことを確認する。**メニューを開いた瞬間に直前のラベルが
  一瞬見えるのは想定内であり、退行ではない** —— 拡張側が退避したプロパティ更新を初回描画を
  ブロックせずに適用するためである（`known-issues.md` 参照）。あってはならないのは、古いラベルが
  *そのまま残る* ことのほう。
- AppIndicator 拡張なしの GNOME で AWT 経路に静かにフォールバックすること（クラッシュ・スタックトレース
  無し）。`DBUS_SESSION_BUS_ADDRESS` 無しの起動でハングも例外も起きないこと。
- Plasma Wayland セッションでも同じ挙動であること。
- アイコン上でホイールを回しても `journalctl --user -f` にエラーが出ないこと。
- メニューから終了した後、`busctl --user list | grep StatusNotifierItem` に残骸が無いこと。
- `GetGroupProperties`/`AboutToShowGroup`/`EventGroup` が正しく動くこと（`ai` / `a(isvu)` 入力の
  デシリアライズは dbus-java 任せで、`DBusSignatureTest` は宣言シグネチャしか保証しない）。おかしい場合は
  引数を `IntArray` / `Array<DBusMenuEventEntry>` に変える。

KDE Global Menu（AppMenu）も同様に自動テストできない（実 X サーバー、`com.canonical.AppMenu.Registrar`
kded モジュール、パネル側のコンシューマが必要なため）ので、KDE Plasma セッションで以下を確認する
（間違えやすい順）:

- Global Menu のコンシューマが設定されていない状態: アプリ内メニューバーは起動後まもなく自動的に
  隠れる（`RegisterWindow` が成功した時点で）。バーが隠れていても **Ctrl+N、Ctrl+W、Ctrl+,、Ctrl+Q、
  Ctrl+R は引き続き動作する**こと（この機能がまさに防いでいる回帰）。**Ctrl+M** と Global Menu が
  公開する**「メニューバーを表示」**チェックボックスの両方でアプリ内バーが復帰し、その選択は再起動を
  またいで保持されること。ショートカットはバーが表示されている状態（ネイティブアクセラレータ）と
  隠れている状態（`MenuShortcutDispatcher`）のどちらでも**ちょうど1回だけ**（2回ではなく）発火する
  こと——この2経路間の受け渡しを誤ると、「フィードを追加」のようなアクション、スター切り替えのような
  `Ctrl+Shift+<文字>` 項目、フィードのリネーム（F2）のようなキー単体項目が二重発火しうる。
- 「アプリケーションメニューバー」パネルウィジェットを追加する: ファイル/表示/記事/フィード/ヘルプが
  正しいラベルでそこに現れ、ショートカットを持つ項目には対応するアクセラレータのヒントが表示される
  こと——単純な `Ctrl+<文字>` 項目（フィードを追加、ウインドウを閉じる、設定、終了、すべて更新、
  メニューバーを表示、検索、OPML のインポート/エクスポート、未読のみ表示）、`Ctrl+Shift+<文字>` の
  記事/フィード項目（既読/未読を切り替え、スター、ブラウザーで開く、URL をコピー、フィードを更新）、
  キー単体のフィード項目（リネーム: F2、削除: Delete——この2つはフィード一覧で選択されている項目
  （フィード・フォルダー・タグのいずれか）に対して動作するため、ラベルは選択項目の種類に追随する）。
  フィードメニューのフィード URL をコピー / サイト URL をコピー / サイトを開く（ショートカット無し）は
  フォルダーに移動とリネームの間に位置する。
- **フォルダー**を選択し、次に**タグ**を選択して、フィードメニューのリネーム/削除ペアが対応する文言
  （「フォルダー名を変更」/「フォルダーを削除」、「タグ名を変更」/「タグを削除」）で有効になっており、
  アプリ内バーが隠れた状態でも**F2 と Delete が Global Menu 経由で発火する**ことを確認する。
  それらより上にあるフィード固有の項目（フィードを更新、タグを設定、フォルダーに移動、
  フィード URL をコピー、サイト URL をコピー、サイトを開く）は、フォルダー/タグ選択時には
  無効のままであること。
- サイト URL が見つかっていないフィードを選択: フィード URL をコピーは有効のままだが、サイト URL を
  コピーとサイトを開くはグレーアウトすること。サイト URL があるフィードを選択すると3つとも有効になる
  こと。
- 代わりにタイトルバーの「アプリケーションメニュー」ボタンを有効にする: 同じ確認を行う。
- 動的な状態（有効/無効の項目、「未読のみ表示」チェックボックスのチェック状態）と、あらゆるクリック
  アクションが、アプリ内メニューと完全に一致すること。
- **グレーアウトされた**項目（クラウドアカウント未接続時の「今すぐ同期」や、何も選択されていない状態の
  フィードメニュー項目など）をクリックしてもそのアクションが一切実行されないこと——これは D-Bus の
  クリックハンドラの `isEnabled()` ガード（`AppMenuBarHost.kt`）が、無効な項目に対してホストが
  それでも配信してくる `clicked` イベントを実際にブロックしていることの確認であり、
  `MenuShortcutDispatcher` がキーボードショートカット経路で既に強制していたのと同じ制約を反映する。
- アプリ内バーを隠した状態（`MenuShortcutDispatcher` が有効）で: 検索欄に入力して Delete/Backspace を
  押すと検索語が編集され、選択中のフィードは購読解除**されない**こと。F2 と Delete がフィード一覧の
  選択項目に作用するのは、フィード一覧自体にフォーカスがあるときだけであること（先に記事をクリックすると
  何も起きず、Global Menu の名前変更・削除の横にも F2/Delete のヒントが表示されない）。グレーアウトした
  項目のキーは飲み込まれずに通過すること（例: 記事一覧で何も選択していない状態の Ctrl+Shift+C は何もせず、
  フォーカスのある部品に届く）。ディスパッチャーの規則は `MenuBarVisibilityTest` がカバーしている。
- `startMinimized`: 最小化した状態で起動し、復元する。Global Menu が正しく populate されること
  （遅延/リトライされる XID 検索の検証）と、準備が整い次第アプリ内バーが隠れることを確認する。
- `systemctl --user restart plasma-plasmashell`: Keryx を再起動せずに Global Menu が動作し続けること
  （`NameOwnerChanged` による再登録の検証）。
- 主要な確認を **Plasma Wayland** セッションでも繰り返す（そこでは Keryx は XWayland クライアントに
  なる）。
- GNOME/XFCE/その他の DE で**退行が無い**こと（レジストラが存在しない → `AppMenuConnection.tryCreate()`
  が `null` を返す → アプリ内メニューバーが表示され、すべてのショートカットが
  ネイティブに動作し、`journalctl --user -f` にエラーが出ない）、および Windows/macOS でも同様
  （経路全体が `isLinux` でゲートされており、macOS は画面上部のメニューバー挙動を変えない）。
- Keryx を終了する: Global Menu のエントリが即座に消えること（死んだプロセスの最後に知っていたメニューが
  古いまま/固まったまま残らないこと）。

`AppMenuConnection` は KDE 固有の前提を持たず、素の `com.canonical.AppMenu.Registrar` インターフェースを
話すだけなので、そのインターフェースが実装されていて X11 ウィンドウ ID が取得できる場所であれば
どこでも同様に動作するはずである（登録は上記 KDE の経路と同じ方法でウィンドウの XID を解決するため、
XWayland の無い純粋な Wayland セッションではここでもアプリ内バーにフォールバックする）——具体的には
`vala-panel-appmenu`（`vala-panel`/`xfce4-panel`/`mate-panel` 向けの Global Menu アプレットで、
クライアント側の GTK モジュール `appmenu-gtk-module`/`unity-gtk-module` と対になる）が該当する。
`vala-panel-appmenu` と `appmenu-gtk-module`/`unity-gtk-module` がインストールされ、パネルアプレットが
追加された XFCE/MATE/Budgie の X11/XWayland セッションで以下を確認する:

- KDE の Global Menu ウィジェットと同じようにパネルアプレットにメニューが現れること。
- 動的な状態（有効/無効の項目、「未読のみ表示」チェックボックス）とあらゆるクリックアクションが、
  アプリ内メニューと完全に一致すること。
- **Ctrl+M** と公開されている**「メニューバーを表示」**チェックボックスの両方でアプリ内バーが復帰
  すること。
- アプレット/モジュールが未インストールの場合、レジストラの無い他の DE と全く同じようにアプリ内
  メニューバーにフォールバックすること（`AppMenuConnection.tryCreate()` が `null` を返す）——
  一部のディストリビューションは `vala-panel-appmenu` を、レジストラが実際にはバス名を所有しない
  状態で出荷していることに注意（既知のパッケージング上の問題。例:
  [Debian #930572](https://bugs.debian.org/930572)）。これはレジストラ側の環境の問題であって、
  Keryx のクライアント側コードが検出・回避できるものではない。

`keryx://` のスキーム登録はユーザーのホーム配下に実ファイルを書き、デスクトップ環境に依存するため、
エンドツーエンドの確認は Linux 実機でしかできない（ユニットテストが担保するのはファイル内容とマージであって、
OS 側のルーティングではない）。パッケージ版をインストールし
（`./gradlew :composeApp:packageDeb` → `sudo dpkg -i`）、一度起動してスキーム登録を
走らせたうえで、以下を確認する:

- `xdg-mime query default x-scheme-handler/keryx` が `keryx-url-handler.desktop` を返すこと。
- Keryx 起動中に `xdg-open 'keryx://oauth2/callback?code=test&state=test'` でウィンドウが前面に来ること。
- Dropbox / OneDrive 連携がどちらもブラウザー往復で完走すること。
- `./gradlew :composeApp:run` では `$XDG_DATA_HOME/applications/keryx-url-handler.desktop`
  （既定 `~/.local/share/applications/keryx-url-handler.desktop`）が**作られない**こと。
- `$XDG_CONFIG_HOME/mimeapps.list`（既定 `~/.config/mimeapps.list`）の無関係なエントリが登録後も
  そのまま残っていること。

`keryx://` と同様、`.opml` ファイル関連付けも OS 統合の挙動であり、同じ手動確認が必要——デスクトップ
3 プラットフォームすべてで（`createDistributable`/`packageDeb` 等でビルドする——`keryx://` スキームと
全く同様、`./gradlew :composeApp:run` では登録されない）:

- **macOS**: `Keryx.app` を一度起動し、Finder で `.opml` ファイルをダブルクリックする → Keryx が
  アクティベートされ、設定がデータタブで開いてインポートボタンにスピナーが出て、そこに結果テキストが
  表示され、購読が反映されること。通知センターには何も追加されないこと。右クリック →「このアプリケーションで開く」→ Keryx でも確認
  する。
- **Windows**: インストール済みアプリを一度起動し、エクスプローラーで `.opml` ファイルをダブルクリック
  する。
- **Linux**: パッケージ版アプリを一度起動し（起動時に登録される）、`xdg-mime query filetype some.opml`
  が `application/x-opml+xml` を報告し、`xdg-mime query default application/x-opml+xml` が
  `keryx-opml-handler.desktop` を報告することを確認したうえで、ファイルマネージャーで `.opml`
  ファイルをダブルクリックする。
- 3 プラットフォームすべてで、Keryx が既に実行中の状態（2 回目の起動）でも繰り返し、シングル
  インスタンス転送が既存のウィンドウをアクティベートし、2 つ目のプロセスを起動せずにインポートする
  ことを確認する。
- 3 プラットフォームすべてで、新しいプロファイルで Keryx を終了した状態から `.opml` ファイルを
  ダブルクリックし（コールドスタート）、初回セットアップが表示されている間 → セットアップがそのまま
  表示され、その上に設定ウィンドウは開かないこと。セットアップを終えると → 設定がデータタブで開き、
  そこでファイルが取り込まれること。
- 読めないファイル（読み取り権限を外したものなど）を開く → 設定 ▸ データにインポートエラーがインライン
  表示されること。
- 大きなインポートの実行中に 2 つ目の `.opml` ファイルを開く → 1 つ目が終わった直後に取り込まれ、
  それ自身の結果テキストが出ること。
- （Android）ファイルマネージャーから `.opml` を「Keryx で開く」でも同じ: 設定 ▸ データが開いて
  取り込まれること（新規インストールではセットアップ完了後）。

### （Android）起動時にデータベースを開くのが遅い・失敗する場合

ロジックは次のテストがカバーする: `AppStartupTest`（各段階が走るスレッド、何度求められても開くのは 1 回、キャンセル、再試行、バックグラウンドの処理によるオープンでデータベース待ちが解けること）、
`HomeLaunchTest`（構築するスレッドでのクエリが無いこと、読み取りと構築の間に強制的に入れたマージ）、`StartupGateTest`、
`DatabaseDriverFactoryDeviceTest`（同時の最初のクエリでもマイグレーションは 1 回、新しいファイルは拒否）。実機かエミュレーターでは、
デバッグビルドの `databases/keryx.db` を（`run-as works.merc.keryx` で）古いスキーマバージョンの大きなファイルに差し替えて起動する
（記事が数十万件あればマイグレーションに数秒かかる）。

- 起動アイコンのあと、動いているスピナーと「データを準備しています…」が出る。画面が固まらない。
- その間に画面を回転しても、Keryx へリンクを共有しても、`.opml` を開いても動く。要求はホーム画面が出てから処理される。
- ホーム画面は保存されていたフィルターで開く。通常の起動では待機画面が出ない。
- `PRAGMA user_version` をビルドより大きくすると、更新を促す画面になり、再試行は出ない。

### （Android）オーバーレイ・スクロールインジケーター

thumb の比率計算そのものは `ScrollIndicatorGeometryTest.kt` が単体でカバーしており、
`ScrollIndicatorOverlayTest.kt`（`desktopTest`）は実際の `LazyListState` を使って
`ScrollIndicatorOverlay` composable 自体をさらに 3 点自動化している: スクロール開始前は非表示で
開始と同時に表示されること（右端ストリップに白以外のピクセルが現れること——alpha が厳密に 1 で
あることまでは見ていない）、その反応がコンポジション途中での `ScrollableState` の差し替え
（下記の検索一覧の切り替えに相当）に追従すること、そしてインジケーターがセマンティクス
プロパティを持つノードを一つも増やさないこと（構造だけの property-less なノードは数えない）。
フェード**アウト**のタイミングと、タッチ入力の邪魔をしないことは、依然として実機か
エミュレーターでしか確認できない——このプロジェクトの Compose Multiplatform
バージョンに対する切り分け用の再現コードで確認した限り、`CompositingStrategy.ModulateAlpha` を
使った `graphicsLayer.alpha` の変更は、同時にレイアウトの他の部分が変化していない状態
（スクロールが実際に止まった後の `delay` + `animateTo` によるフェードアウトがまさにこれに当たる）
で単独に起きた場合、`captureToImage()` には（不透明化・透明化どちらの方向でも）反映されない。
スクロール**中**に不透明になる遷移は、スクロール自体が継続的にレイアウトを変化させ続けるため
この問題の影響を受けない。これはテスト基盤側の制約であり実装側の不具合ではないため、残りは
手動で確認する:

- 記事一覧を勢いよくフリックすると、右端に細いピルが即座に現れ、一覧が実際に動いている間
  （指を離した後のフリング減速中も含む——指が触れている間だけではない）不透明を保ち、実際に
  静止してから約 1 秒でフェードして消える。ライト・ダーク両テーマで、重なる記事カードの上でも
  視認できる濃さであること。
- フェードの途中で新たにスクロールを始めると、フェードしきって再び現れるのではなく即座に
  不透明へスナップバックすること（点滅しない）。
- 記事一覧を検索し、結果を表示させてからクエリをクリアして元の一覧に戻し、その一覧を
  フリックする——インジケーターが引き続き表示されること（`ScrollIndicatorOverlayTest.kt` が
  composable レベルで自動化している切り替えの、実アプリでの実例にあたる: `ArticleListPane` は
  同じ呼び出し位置でベースと検索の `LazyListState` を切り替えるため、インジケーター自身の
  エフェクトもその切り替えに追従する必要があり、初回コンポジション時にたまたま渡された状態に
  固定されたままではならない）。
- 一覧の末尾までスクロールすると、つまみがトラックの下端に到達し、決してナビゲーションバーの
  下に潜り込まないこと——3 ボタンナビゲーションとジェスチャーナビゲーションの両方で確認する。
- フィード一覧（サイドバーとしても、ドロワーとしても）で同じインジケーターが表示され、
  ドロワー自身の Settings フッター行を覆わずその上で止まること。
- つまみの真上を押してそのままドラッグしても、フィードの並べ替えドラッグは一切始まらないこと
  ——インジケーターは自身のポインタ入力を一切持たないため、押下はその下の一覧にそのまま届き
  ただスクロールするだけになる。同じ場所を長押しすれば行のコンテキストメニューは通常どおり
  開くこと。
- フィード一覧は行の高さが不揃い（スティッキーヘッダー、フォルダーヘッダー、区切り線）なので、
  スクロール中につまみの長さがわずかに伸縮して見える——これは想定どおり（Android 自身の一覧が
  使うのと同じ推定値であるため）だが、つまみがトラックからはみ出したり、スクロール方向と逆に
  動いたりしてはならない。
- 物理キーボードを接続したタブレットで J/K や矢印キーを使って記事一覧を送っても、
  インジケーターが一瞬点灯する——これは `RecyclerView` 自身のプログラムによるスクロールと
  同じネイティブな挙動であり、不具合ではない。
- セットアップ画面を最大フォントサイズ（1.4×）でスクロールしても同じインジケーターが表示され、
  ステータスバー・ナビゲーションバーには掛からないこと。
- TalkBack を有効にして記事一覧を線形にスワイプしても、インジケーター上で止まることはない
  ——インジケーターは自身のアクセシビリティノードを一切持たない（`ScrollIndicatorOverlayTest.kt`
  でも直接カバー済み）。

### （Android）記事リーダーのスクロールバー

`setNativeWebViewScrollbarColor`（`platform/NativeWebViewScrollbar.android.kt`）は、リーダーの
`android.webkit.WebView` に対して `View#setVerticalScrollbarThumbDrawable`／
`setHorizontalScrollbarThumbDrawable` を直接呼び出す——これを検証する単体テストも計装テストも
存在しない: 実際の `WebView`（JVM 単体テストでは使えない）が実際のピクセルを塗る必要があり、
それは人間の目でしか確認できない（計装テストのアサーションでも確認できない）。API 29 以降を
動かす実機かエミュレーターで手動確認する（それより前の OS ではこの経路は仕様上 no-op のまま）:

- アプリのテーマをダークにし、スクロールできる長さの記事を開く——スクロールバーのつまみが
  ダークなリーダー背景の上で明確に視認できること（そこではほとんど見えないライトテーマのグレーの
  ままではないこと）。
- 記事を開いたままアプリを再起動せずにテーマをライト/ダーク/システムで切り替える——つまみの色が
  即座に追従し、記事一覧自身のスクロールインジケーターと同じ色になること。
- 画面幅より広いコンテンツ（`<table>` や `<pre>` ブロック）を含む記事を開いて水平にスクロール
  する——水平スクロールバーのつまみも同様に塗られていること。
- 隣の記事へスワイプしてから元の記事へスワイプで戻る——カルーセルが保持する 3 枚のページ
  （下記「記事リーダーのスワイプページャ」参照）それぞれで正しい色のスクロールバーが表示される
  こと（直前にテーマが変わった時点でアクティブだった 1 枚だけでなく）。
- Material You 対応端末（Android 12+）で壁紙由来の動的カラースキームを切り替える——記事一覧
  自身のインジケーターと同じように、スクロールバーのつまみも新しい `outline` 色に追従すること。

### （Android）記事リーダーのスワイプページャ

ジェスチャー自体の閾値は `ArticleSwipeNavTest.kt` / `ArticleSwipeGestureTest.kt` が、ページと選択の
同期は `ArticleReaderPagerSyncTest.kt` がカバーしているが、いずれも実際の `WebView` をホストしていない。
ページが composition に残ることで読み位置が本当に保たれるか、実機で 3 枚の `WebView` がどう振る舞うか
は、端末でしか確認できない。特記なき限りスマホサイズの実機/エミュレータで確認する:

- 長い記事を途中までスクロールし、次の記事へスワイプしてから戻る: **同じ位置から再開する**
  （先頭に戻らない）。
- 2 記事以上離れてから戻る: 先頭から始まる（`ArticleWebViewCarousel` のスロット再利用の想定どおりの
  限界 — `app-architecture.ja.md` 参照）。
- 記事一覧へ戻って同じ記事を開き直す: これも先頭から始まる（想定どおり）。
- 長い記事を縦フリックで読み進め、何回かは（横より縦に多く動かしたまま）斜めになるように操作する。
  1 回は真下に始めて途中から横に逸らす: 記事が勝手に変わらない。フリックを連続させている最中の
  ジェスチャーは、向きに関わらず開始時刻だけで拒否される（`SWIPE_AFTER_VERTICAL_LOCKOUT_MS`）。
- 続けて一拍おいてから、明確に横優勢の斜めドラッグを行う: こちらは**ページが切り替わる**——斜めで
  あること自体ではなく、縦方向が優勢であることによって拒否される。45 度をわずかに超えた程度の
  斜めはやはり切り替わらない。`swipeArmsHorizontally` は横方向の移動量が縦を単に上回ることではなく、
  十分に上回ること（`SWIPE_DIRECTION_RATIO`）を要求するため。
- スワイプ中に空白の帯が出ず、入ってくるのは次の記事の実際の内容である。指への追従が滑らか。
- 次の記事へのスワイプを繰り返す。同じ2記事間を何度往復しても、ドラッグ開始時に離れる側の記事が
  一瞬空白になることがない（過去のリグレッション——ページャ自身の遅延コンポーズされるページスロットが
  背後のネイティブ `WebView` を破棄・再構築していた。修正内容は `app-architecture.ja.md` の
  「記事リーダー」節参照）。
- 先頭/末尾の記事では、ドラッグしても少しだけ動いて離すと戻る。
- 「未読のみ」表示のままスワイプし続ける: 表示中のページが消えたりページが飛んだりしない。
- スワイプ中にバックグラウンド更新やクラウド同期を走らせる: 表示中の記事が入れ替わらない。
- **タブレット幅で起動直後**（2 ペイン・未選択）: リーダーは placeholder のままで、先頭記事が黙って
  既読にならない。一覧から 1 件選ぶとページャに切り替わる。
- スマホ幅とタブレット幅の間で回転させる: 表示中の記事は同じままである（読み位置の保持までは
  期待しない）。
- 手元で最も低スペックな端末で、しばらくページを行き来する: `WebView` 3 枚でスクロールがつっかえたり
  アプリが kill されたりしない。
- **デスクトップ**（`PaneLayout.Triple`）: 記事を選択してもウインドウ全体がちらつかず、J/K も従来
  どおり効く（この経路は単一の無条件コンポーズのリーダーのままである）。
- コミット閾値（ペイン幅の30%）を超えてドラッグしたあと、ゆっくりと閾値を割り込む位置まで
  戻し、フリング速度のしきい値を大きく下回るゆっくりとした動きで指を離す（キャンセルされる
  スワイプ）: 記事は変わらず、その未読状態（記事一覧で確認）も変化しない——隣のページの本文は
  取得されるが、それだけで既読になってはならない。
- 自己遷移するリンクや埋め込み（`location.href` を書き換えるスクリプト、メタリフレッシュなど）を
  含む記事を配信するフィードを購読する: その記事が**隣**になるようにスワイプしても（実際に
  スワイプして到達しない限り）外部ブラウザが開いたりどこかへ遷移したりしない。実際に到達した
  ときだけ起こる。
- TalkBack をオンにした状態で: 現在開いている記事の本文を線形スワイプで読み終えても、隣の
  未到達の記事の本文へ続けて入り込まない。「次/前の記事」カスタムアクションで記事間を移動すると、
  遷移先のタイトルが読み上げられる。

### （Android）通知センターの行とフォアグラウンドのアラート Snackbar

通知センターの入口の描画位置は `NotificationCenterPlacementTest.kt` がカバーする: フィード一覧の
フッターの行で、常に表示し、記事一覧には置かない。狭いレイアウトではドロワーから開き、ドロワーの
ボタンが件数をバッジで示す（`error-design.md` の「Notification Center」参照）。Snackbar の方針自体は
`ForegroundAlertSnackbarTest.kt` / `NotificationCenterViewModelTest.kt` がカバーする。テストで
確認できないのは、Snackbar がプラットフォーム上で実際に**見える**かどうかと、`LocalWindowInfo` の
フォーカスフラグが実機で想定どおりに振る舞うかどうか。スマホサイズの実機/エミュレータで確認する:

- クラウド連携済みの状態で機内モードのまま起動する: 起動時同期が失敗して Snackbar が出て、
  アクションから設定のクラウド同期カテゴリの画面が直接開くこと。
- 到達不能な URL のフィードを購読して更新する: Snackbar のアクションが、フィード一覧ではなく
  **そのフィードの記事一覧**に着地すること。
- 記事を開いた状態でアラートを発生させる: Snackbar がリーダーの `WebView` より上に描かれること。
- 3 ボタンナビ・ジェスチャナビの両方で、Snackbar がナビゲーションバーと重ならないこと。
- 設定ダイアログを開いている間（または通知シェードを下ろしている間）にアラートを発生させる:
  その間は通知されず、閉じた時点で Snackbar が出ること。もしその場で通知されて下に隠れてしまう
  場合、このプラットフォームでは Compose の `Dialog` に対して `LocalWindowInfo.isWindowFocused` が
  false にならないということなので、gate を外すのではなく既知の制限として記録する。
- 横向き（2 ペイン）とタブレット幅（3 ペイン）で、通知の行がちょうど 1 つであること（2 ペインではドロワーの中、
  3 ペインではサイドバー）。ドロワーを閉じているときは、ドロワーボタンのバッジが正しい件数を示すこと。
- クラウド同期接続時に、フィード一覧ツールバーのアイコン——フィード追加・更新・同期（同期は接続中のみ
  表示）——が折り返さず収まること（OS の表示サイズを最大にした状態でも）。
- 電話幅の 設定 ▸ クラウド同期（プロバイダー接続済み）で、プロバイダー名が 1 行に収まり、末尾の
  アイコンボタン 2 つが横に並ぶこと（OS の表示サイズ最大＋アプリの文字サイズ最大でも）。
  - 未接続行では、連携ボタンが primary 塗りであることを確認する。
  - 接続済み行では、リセットが errorContainer 塗り、連携解除が枠線であり、いずれも接続済み行の
    ティール地の上で判別できることを確認する。
  - どちらの行でも、各アイコンを長押ししてツールチップを確認。リセット実行中はスピナーが器の上で
    見えること・行の高さが変わらないこと。ライト／ダーク両テーマで確認する。

### （Android）URL コピーの Snackbar

共通のコピー処理がいつ Snackbar を出すかは `ArticleUrlCopierTest.kt` がカバーしている。どの経路からでも
実際に表示されることをエミュレータで確認する:

- API 26〜32 の電話幅で、記事一覧が表示されている（リーダーが無い）状態で行を長押し →「URL をコピー」:
  「URL をコピーしました」の Snackbar がちょうど 1 つ出ること。タブレット幅で選択中ではない行を長押しして
  コピーしても Snackbar はちょうど 1 つで、リーダーのコピーボタンは ✓ にならないこと（別の記事を表示して
  いるため）。リーダー自身のボタンでコピーしてもちょうど 1 つ出て、✓ も表示されること。素早く 2 回
  コピーしても、画面に残る Snackbar は 1 つだけで、2 つが順番に出ないこと。
- API 33 以降では、これらのどの経路でもアプリからは Snackbar が出ないこと（OS 自身のクリップボード確認のみ）。

### （Android）Ctrl+Shift+R による一覧の更新

`articleListOnScreen` は `HomePaneLayoutTest` がカバーしている。ハードウェアキーボードをつないだ
エミュレーターで確認する:

- 記事一覧が画面にあるとき（スマートフォン幅・タブレット幅、大型タブレットの 3 ペイン）、Ctrl+Shift+R で
  引っ張って更新のインジケーターが表示され、引っ張ったときと同じく選択中の一覧のフィードが更新されること。
- スマートフォン幅で記事を開いている（リーダーだけを表示している）とき、Ctrl+Shift+R は何もしないこと。
  スマートフォン幅・タブレット幅でフィード一覧のドロワーを開くと、閉じるまで Ctrl+Shift+R は何もしないこと。
- 検索結果を表示している間、Ctrl+Shift+R は何もしないこと。

### （Android）名前変更中の TalkBack での並べ替え

名前変更中の行があるあいだ並べ替えの操作が公開されないことは `FeedListDragTest.kt` がカバーしている。
エミュレーターで TalkBack を有効にして確認する:

- 編集欄が開いていないとき、フィード行・フォルダー行の TalkBack の操作メニューに、移動できる方向の
  「上に移動」/「下に移動」が表示されること。その行の名前変更を始める（長押し → 名前を変更、または
  ハードウェアキーボードの F2）と、編集欄が開いているあいだはその行にも他の行にも移動の操作が表示されず、
  ドラッグハンドルからもドラッグが始まらないこと。編集欄を閉じる（× または Enter）と操作が戻ること。

### （Android）設定のカテゴリ一覧

設定がどこで開くか、戻る操作で何が起きるかは `SettingsEntryTest.kt`・`TabDialogBackTest.kt`・
`SettingsDialogTabStateTest.kt` がカバーしている。Android の画面そのものはエミュレーターまたは実機で確認する:

- フィード一覧の「設定」行からカテゴリ一覧（タイトルは「設定」）が開くこと。カテゴリをタップすると、
  そのカテゴリ名をタイトルにした画面が開くこと。上部バーの戻る矢印とシステムの戻る（ジェスチャー・
  3 ボタンとも）のどちらでも一覧に戻り、一覧ではどちらでも設定が閉じること。
- 同期エラー通知のアクションでクラウド同期カテゴリの画面が直接開くこと。新バージョン通知のアクションで
  アップデートが開き、更新確認がちょうど 1 回行われること。どちらも戻ると一覧になること。
- 一覧とカテゴリの画面のそれぞれで回転しても、その画面のまま（カテゴリのスクロール位置も含めて）残ること。
- TalkBack で、各カテゴリ行がその名前の 1 項目として読み上げられ、戻る矢印が「戻る」と読み上げられること。
- タブレット幅でも、一覧とカテゴリの画面がダイアログ内に欠けずに収まること。

### （Android）リーダーからの予測型バック

ジェスチャーの状態機械、ペインのオフセット、確定・キャンセル・プレビュー無しの各結果は
`ReaderBackGestureTest.kt` が、プレビュー中に記事一覧がリーダーの背面に compose され、リーダーが
再生成されないことは `NarrowPaneRowTest.kt` がカバーしている。ジェスチャーそのものは電話幅
（`PaneLayout.Single`）のエミュレーターまたは実機で、Android 13（開発者オプション「予測型『戻る』アニメーション」を
有効にして）・14・15・16 で確認する:

- スクロールした記事一覧から記事を開き、どちらかの端から戻るスワイプを始めて止めると、リーダーが指に
  ついて動き、背面に記事一覧が離れたときの位置で見えること。リーダーのページが白く点滅したり再読み込み
  されたりしないこと。
- スワイプをキャンセルする（端まで戻して離す）と、リーダーが同じページ・同じスクロール位置のまま元に
  戻ること。あとで一覧に戻ったとき、背面の一覧が動いたり選択が変わったりしていないこと。
- スワイプを完了すると、リーダーが出ていき、記事一覧はそのまま（跳んだり再スクロールしたりせず）で、
  読んでいた行が 1 回フラッシュすること。
- 3 ボタンナビゲーション、および開発者オプション無しの Android 13 では、戻るで即座に一覧へ戻り、
  フラッシュすること。
- ほかの場面では、開いたドロワーは戻るで閉じ（ドロワー自身の予測型アニメーション付き）、展開した検索バーが
  閉じ、ダイアログとボトムシートが閉じ、設定は段階的に戻り（カテゴリの画面 → 一覧 → 閉じる）、記事一覧
  自体ではアプリを離れる（システムのホームへ戻るプレビュー付き）こと。

### （Android）プロセス終了後のリーダーの復元

復元の規則は `ReaderScrollRestorationTest`（`:shared`）が、保存状態は `ReaderScrollRestorationSaverTest` が
カバーしているが、プロセスやレンダラーの終了そのものにはエミュレータか実機が要る。本文が数画面分あり画像を含む記事で:

- 記事を開いて半分ほどスクロールし、ホームに戻ってから `adb shell am kill works.merc.keryx` を実行する。
  履歴画面から Keryx を開き直すと、同じ記事が同じ位置で表示され、画像の読み込み中もその位置に留まる。
- 画像の読み込みが終わる前に、復元された記事をスクロール（またはタップ）する: 動かした位置に留まり、
  元の位置へ引き戻されない。
- 記事を表示したまま WebView のレンダラーを終了させる（root 化できるエミュレータで `adb root` のあと、
  WebView のレンダラーを動かしている `sandboxed_process` を `adb shell pidof` で調べて `adb shell kill` する）:
  Keryx は落ちず、記事がもとの位置で表示し直される。
- TalkBack をオンにして 1 つ目の手順を繰り返し、画像の読み込みが終わる前に TalkBack の 2 本指スワイプで
  復元された記事をスクロールする: 復元した位置へ引き戻されない。

### リーダーの読み込み表示

規則は `ReaderLoadingIndicatorTest`（`:shared`）が、Compose 側は `ReaderLoadingBarTest` と
`ArticleDetailPaneTest` が、SwiftUI のリーダーが受け付けるメッセージは `ReaderLoadingProgressTests`
（`KeryxTests`）がカバーしているが、ネットワークそのものは手動で確認する。ネットワークを遅くして（Mac では
Network Link Conditioner、Android ではエミュレータのネットワーク速度設定）記事を開く:

- 少したつとリーダーのツールバーの下端（Android、Windows、Linux）またはリーダーの上端（macOS）に細い
  バーが、あるいはリーダーの上部中央、ツールバーのすぐ下（iOS）に回転するスピナーが現れ、本文が表示されると、画像の読み込みが続いていても消える。現れたり消えたりしても、リーダーや
  ツールバーの中は何も動かない。
- ネットワークを遅くしなければ、記事を開いてもバーはまったく出ない。
- 遅い記事から別の記事へ素早く切り替える: バーは新しい記事に従う。Android と iOS では、読み込み済みの隣の
  記事へスワイプしてもバーは出ない。
- TalkBack や VoiceOver では、バーにフォーカスすると「記事を読み込み中」と読み上げられ、現れたときに
  アナウンスはされない。

### リーダーは本文より先にヘッダーを表示する

ヘッダーを先に出すかどうかは `ReaderHeaderBeforeBodyTest`（`:shared`）が、Compose 側のプッシュの順序と
代替の経路は `ReaderHeaderPushTest`・`ReaderDocumentTest`・`ArticleDetailPaneTest` が、Android のカルーセルの
隣のページが表示中のページの文書を待って自分の文書を保留すること（どちらが先に動いてもその順に送ること、
タイムアウトや画面に入ったときに解除されること、前の選択や前の保留では解除されないこと）は
`ReaderNeighbourHoldTest` が、SwiftUI のリーダーで
ヘッダー段階を終える合図——パースではなくヘッダーの描画、記事を切り替えた後の古い描画、描画が来ないときの
タイムアウト、画面外のビューが文書を直接読み込むこと——は `ReaderHeaderStageTests`（`KeryxTests`）が、
共有の描画スクリプトとヘッダーだけの文書は `ArticleWebViewHtmlTest` がカバーしているが、エンジンがヘッダーを
描き、描いたまま保つかどうかは手動で確認する。本文の先頭が `<script src="…/slow.js"></script>` で、そのスクリプトを
サーバーが数秒たってから返すような項目を持つフィードを（ローカルサーバーでよい）用意し、各プラットフォーム——
とりわけ macOS と iOS（WebKit）——で開く:

- 別の記事からその記事に切り替えると、タイトル・フィード名・日付がすぐに表示され、読み込み表示は出たままに
  なる。本文はスクリプトの実行後に表示される。待っている間ずっとヘッダーが画面に残る。リーダーが空白に
  なるなら、ヘッダーが描かれる前に記事全体の文書を読み込んでいる。
- 遅い記事のヘッダーが表示されている間に別の記事へ切り替える: 別の記事が表示され、遅い記事の本文がそれを
  置き換えることはない。
- ふつうの記事を表示中にテーマ（または文字サイズ）を変える: ヘッダーだけの段階を挟まず、その場で描き直される。
- Android と iOS で、表示中の記事の本文が表示されてから、リーダーが用意している隣の記事へスワイプする: その記事は
  すでに全体が表示されており（画面外のビューは自分のヘッダー段階を挟まずに文書を読み込む）、スワイプして戻ると
  前の記事のスクロール位置は保たれている。
- Android で、本文がなかなか届かない記事を開いた直後、その本文が表示される前に隣の記事へスワイプする: 隣の記事は
  表示中のページのために文書を保留していたので、まずヘッダーが表示され、すぐに本文が入る。スワイプ元の記事を
  それ以上待つことはない。
- Android で、本文が**同じ**遅いスクリプトの URL（`Cache-Control: no-store` で返す）を読む記事を複数用意し、
  スマートフォンの幅で、リーダーを開いていない状態から（選択が変わっても残るページがそのスクリプトをまだ
  ダウンロードしていないように）、本文が保存済みの（保留のタイムアウトより十分早く届く）記事を一覧から開く:
  本文は、対照（記事ごとに別のスクリプト URL にしたもの）とほぼ同じ時間で表示され、隣のページによる同じ
  スクリプトのダウンロードの後まで待たされない。合否は時間で決める。サーバーログのスクリプトのリクエストの順序は、
  失敗したときに見るものにとどめる。先に文書を送っても Chromium のリクエストの順序は保証されないからである
  （[known-issues.ja.md](known-issues.ja.md) の該当項目を参照）。
- バックグラウンドでプロセスが終了させられた後に読んでいた位置を復元するとき（上の「（Android）プロセス終了後の
  リーダーの復元」を参照）、記事は先頭ではなくその位置に戻る。

### （iOS）サイドバー

iOS のサイドバーは UIKit のコレクションビューである（[app-architecture.ja.md](app-architecture.ja.md) の
「サイドバー（iOS）」を参照）。ドロップの対応付けは `SidebarDropResolverTests` で確かめているが、操作そのものは
シミュレーターか実機で確かめる必要がある。iPhone と iPad（縦横とも）で、フォルダー、フォルダーなしのフィード、
タグがある状態で：

- フィードの行を長押しして、閉じたフォルダーの行に重ねる。行がハイライトされ、約 0.5 秒でフォルダーが開き
  （選択はされない）、離すとフィードがそのフォルダーに入る。
- フィードを「フォルダーなし」のヘッダーに重ねると、フォルダーから外れる。タグの行に重ねると、タグが付く
  （タグを開くと一覧に出る）。
- フィードを行の間に動かす（同じフォルダーの中、別のフォルダー、フォルダーの末尾、空のフォルダーの下、フォルダー
  なしのフィードの間）。そこに隙間が開いてフィードが入り、開いた隙間の上で指を止めてもちらつかない。
- すべて／スター付きの上、タグの中、フォルダーのヘッダーと最初のフォルダーの間、閉じたフォルダーのすぐ下では、
  ドロップできない表示になり、離しても何も変わらない。
- フォルダーをフォルダーの間に動かすと並べ替わり、フォルダーがドロップ先としてハイライトされることはない。
  持ち上げたときに開いていたフォルダーは、終わった後も開いている。
- 動かさずに長押しするとコンテキストメニューが開く（行も選択される）。押してすぐ動かすと、代わりに行が持ち
  上がる。名前変更中の行はドラッグできない。
- タップは今までどおり選択になる（iPhone では記事一覧を開く）。フォルダー、タグ、セクションの開閉状態は再起動
  後も残る。

### （iOS）リーダーのページャー

iOS のリーダーのスワイプページャーは `UIPageViewController` である（[app-architecture.ja.md](app-architecture.ja.md)
の「Apple ネイティブアプリ（SwiftUI）」を参照）。前後の記事の引き当てと保持する範囲は `ReaderPageSourceTests` で
確かめているが、ページ送りそのものはシミュレーターか実機で確かめる必要がある。iPhone と iPad（縦横とも）で、
本文が 1 画面より長い記事が数十件あるフィードを使って：

- スワイプすると、一覧と同じ順で次／前の記事に移る。先頭と末尾の記事では跳ね返るだけ。
- 既読になるのはスワイプで止まった記事だけで、横に見えていた隣の記事は未読のまま。
- 記事を下までスクロールし、1 つ隣へスワイプしてすぐ戻ると、元の位置のまま。2 つ離れてから戻ると先頭から。
- 縦方向が強いドラッグはページ送りではなく記事のスクロールになる。フリックでスクロールした直後のスワイプでも
  ページは送られない。
- 一覧で別の記事を選ぶ、またはハードウェアキーボードの J/K で、ページャーがその記事に移る。検索結果を表示して
  いる間は、スワイプで検索結果を順に移る。
- VoiceOver をオンにすると、三本指スワイプでページが送られる。
- 回転しても、また（iPad で）リーダーのみと 2 ペインの表示が切り替わっても、同じ記事が表示されている。
- クラッシュしない（v0.26.0 のクラッシュの回帰確認）: 新しい記事が増えるフィードを引っ張って更新し、その
  更新が反映される間に一覧の末尾近くの記事を開いて、すぐエッジスワイプで一覧へ戻る。これを繰り返す。更新
  なしで、開いてすぐ戻るだけの繰り返しも行う。

### （iOS）記事一覧に戻る操作

`ArticleListScrollRequestTests` は、一覧が行を表示していると判定される条件を確認する。一覧が画面に戻ってから
スクロールが行われるかどうかと、クラッシュそのもの（v0.27.0 の戻る操作でのクラッシュ。[app-architecture.ja.md](app-architecture.ja.md) の
「記事一覧（iOS）」を参照）は、シミュレータか実機で確認する。iPhone で、記事が数十件あるフィードを使う:

- クラッシュしない: 記事を開いて数件スワイプし、画面端のスワイプで一覧に戻る。戻るボタンでも、更新や同期の
  反映中にも繰り返す。画面端のスワイプを途中でキャンセルしてから戻る操作も試す。
- 画面に出ていた行より先までスワイプしてから戻ると選択行が表示され、戻った後に一覧が大きく動かない。
- 記事を開いてアプリをバックグラウンドに送り、iOS に終了させてから再起動して Reader に復帰し、一覧に戻る。
  選択行が表示され、次に触った行が動かない。
- サイドバーで同じ項目を選び直すと一覧はそのままの位置に留まり、フィルタを切り替えると先頭に戻る。
- 一覧を引き下げて更新し、サイドバーに戻って同じ項目を選び直し、もう一度引き下げる: どちらもスピナーが出る。
  引き下げで検索欄も出てくる iOS 17・18 では、スピナーが更新の終わりまでちらつかずに出続ける。
- 戻ったときに、読んでいた行のフラッシュが出る。
- iPad の 3 ペイン表示と縦向きで、ハードウェアキーボードによる画面外の記事の選択とフィルタ切替で一覧が
  スクロールする。

### （iOS）記事一覧のタイトル

iOS 17 または 18 と、iOS 26 以降のそれぞれで、iPhone と iPad について確認する。

- 一覧の名前は最初からバーに出ていて、どこまでスクロールしても残る。別のフィードを選ぶと、すぐにその名前に
  変わる。
- 狭い iPhone（iPhone SE）で長いフィード名を表示すると、名前はバーで省略され、表示モードのメニューと全既読は
  ツールバーのボタンのまま残る。
- 空の一覧、記事のないスター付きモード、結果のない検索では、見出しなしでメッセージが出る。
- 検索フィールド: iOS 26 以降の iPhone では下のバー、それ以外はバーの下に出る。iOS 26 以降の iPad では、一覧を
  下に引くと出てきて、⌘F でも開ける。

### （iOS）終了後のホーム画面の復元

復元した列とリーダーの位置をいつ使い、いつ取り消すかは `HomeRestorationTests` が、復元の規則は
`ReaderScrollRestorationTest`（`:shared`）がカバーしているが、iOS 自身による終了とシーンの復元には
シミュレータか実機が要る。iPhone で、本文が数画面分あり画像を含む記事を用意し、Keryx を Xcode から起動して:

- 記事を開いて半分ほどスクロールし、ホーム画面に戻ってから Xcode でアプリを停止する（iOS がバックグラウンドで
  終了させた場合と同じくシーンの状態が残る）。もう一度起動すると、記事一覧ではなくリーダーが最初から表示され、
  同じ記事の同じ位置にあり、画像の読み込み中もその位置に留まる。
- 記事一覧の表示中（リーダーを開いていない状態）に同じことをする: 再起動すると記事一覧が表示される。
- 代わりに App スイッチャーから Keryx を終了してから起動し直す: サイドバーから始まる。
- 記事を開いたまま WebContent プロセスを終了させ（シミュレータなら Mac 上で
  `pkill -f com.apple.WebKit.WebContent`、実機なら iOS が回収するまで他のアプリを開く）、Keryx に戻る:
  記事がもとの位置で表示し直される。
- VoiceOver をオンにして 1 つ目の手順を繰り返し、画像の読み込みが終わる前に 3 本指スワイプで復元された記事を
  スクロールする: 復元した位置へ引き戻されない。

### （SwiftUI）起動が遅い・失敗する場合

開始を待つものと、それぞれの待ちの終わり方は `StartupGateTests` が、データベースを開くスレッド、失敗・キャンセルした起動の
後始末、起動とバックグラウンド更新は ID 付け替えの初回読み込みを待たず `prepareHome` だけが待つこと（付け替えられたタグのフィルターを
検証済みで復元すること）、待っている `prepareHome` を close が止めることは `KeryxSdkTest` がカバーする。macOS では、記事が数十万件ある古いスキーマバージョンの `keryx.db` を置いた仮の
ディレクトリを `KERYX_DATA_DIR` で指定し、アプリのバイナリを起動する:

- 「データを準備しています…」が出て、ウィンドウは固まらない。そのあと、保存されていたフィルターと記事でホーム画面が開く。
- 保存されていたテーマと「最小化で起動」は、待っている間も含めて最初から効く。
- 待っている間に開いた `.opml` は、ホーム画面が出てからインポートされる。
- メニューバーのファイルメニューは、待っている間（項目は無効）も、どの起動のあとも、ホーム画面が出てから（項目は有効）も表示される。
- `PRAGMA user_version` をビルドより大きくすると、更新を促す画面になり、再試行は出ない。読めないデータベースでは、
  ファイルを直してから「再試行」を押すとホーム画面が開く。

### （SwiftUI）URL コピーのフィードバック

SwiftUI 版で記事の「URL をコピー」を行う経路は、すべて `HomeObservable.copyArticleUrl` を通る
（判定そのものは `ArticleUrlCopy` で、`ArticleUrlCopyTests` がカバーしている）。macOS（およびリーダーが
一覧と画面を共有する iPad）で、画面上で次を確認する:

- 記事行を右クリック（iPad では長押し）して「URL をコピー」を選ぶ: 記事 ▸ URL をコピー（⌘⇧C）や
  ボタン自身と同じように、リーダーのコピーボタンが ✓ になり、ペーストボードにはその記事の URL が入っていること。
- フィード ▸ フィード URL をコピー / サイト URL をコピーは URL をコピーするが、リーダーの ✓ は**出さない**こと
  （リーダーが表示しているのは記事であり、そのフィードではないため）。
- （macOS）これらのどれでもトーストは出ないこと: 画面上の確認はリーダーの ✓。
- （macOS）VoiceOver をオンにして、リーダーが表示していない行のコンテキストメニューをキーボードから開き
  （VO-Shift-M。行は選択されない）、「URL をコピー」を選ぶ: 「URL をコピーしました」がちょうど 1 回読み上げられ、
  リーダーの ✓ は出ないこと。
- （iOS、iPhone と iPad）リーダーが表示している記事以外の記事行を長押しして「URL をコピー」を選ぶ: 画面下部に
  「URL をコピーしました」のトーストが出て約 2 秒後に消え、リーダーの ✓ は出ないこと。消える前にもう一度コピーすると、
  早く消えずにそこからさらに約 2 秒表示されること。
- （iOS、iPhone 幅）リーダーから記事一覧に戻り（リーダーが画面に無い状態）、行（今読んだ行を含む）を長押しして
  「URL をコピー」を選ぶ: トーストが出ること。リーダー自身のボタン（ハードウェアキーボードがあれば ⌘⇧C）からの
  コピーでは、✓ とトーストの両方が出ること。
- （iOS）VoiceOver をオンにして、行のメニューから、またリーダーのボタンから URL をコピーする: どちらのコピーも
  「URL をコピーしました」がちょうど 1 回読み上げられ（読み上げ中にメニューが閉じても途切れない）、VoiceOver の
  フォーカスはトーストに移らないこと。トーストが出ている間にスワイプでトーストへ移ると「URL をコピーしました」と読まれること。
- （iOS）記事一覧を古い順にし、一覧の下端に新着ピルが出ている状態で URL をコピーする: トーストはピルを覆わずに
  その上に出て、どちらも読めること。

### （SwiftUI）記事行メニューの既読状態

SwiftUI 版の記事行のコンテキストメニューの既読項目は、メニューが開いた後の行の状態からラベルが決まり
（共有の `articleReadAfterContextMenuOpen`。`ArticleReadAfterContextMenuOpenTest` がカバー）、各項目はトグルではなく
その明示的な状態を設定する。macOS では、メニューを開くと行が選択されるかどうかをポインタのホバーから予測する
（`ArticleRowMenuState.opensBySelecting`。`ArticleRowModelTests` がカバー）。その予測には、右クリックによる選択と
同じホバー（`ContextMenuSelectionTracker`。`ContextMenuSelectionTrackerTests` がカバー）を使う。右クリックによる選択が反映された後に
SwiftUI がメニューを作り直すかどうかと、ホバーからの予測が当たるかどうかは実際のアプリでしか確認できないため、
次を確認する:

- （macOS）ポインタを未選択の未読の記事行に置いて右クリックする: 行が選択され（既読になり）、メニューには
  「未読に戻す」と表示される。それを選ぶと記事は未読のままになる（その時点で ⌘⇧U を押した場合と同じ）。
  スターの項目は記事の現在のスター状態に合っており、選ぶとその逆になる。
- （macOS）ポインタを行から外した状態（例: リーダーの上）で、VoiceOver カーソルを未選択の未読の記事行に移し、
  VO+Shift+M でメニューを開く: メニューには「既読にする」（行の現在の状態）と表示され、行は選択されない。
  選ぶと記事が既読になる。（ポインタがたまたまその行の上にある状態で VO+Shift+M で開くのは既知の制約で、
  メニューには「未読に戻す」と表示され、選んでも何も変わらない。）
- （macOS）ポインタを行の上に置いたまま、キーボードかスクロールホイールでリストをスクロールし、ポインタを動かさずに
  未選択の未読の別の行がポインタの下に来るようにしてから右クリックする: 選択されるのはその時点でポインタの下にある行で、
  そのメニューには「未読に戻す」と表示される。
- （macOS）未読に戻した選択中の行を右クリックする: メニューには「既読にする」と表示され、それを選ぶまで記事は
  未読のまま（行は選択し直されない）。
- （iOS）未読の行を長押しする: 何も選択されず、メニューには「既読にする」と表示され、選ぶと記事が既読になる。

### （SwiftUI）ファイルメニューからの OPML

SwiftUI のファイルメニューのインポート／エクスポートは要求を出すだけである（`OpmlTransferObservable`。
`OpmlTransferObservableTests` がカバー）。macOS で確認する:

- ファイル ▸ OPML をインポート…（⌘I）で設定がデータタブで開き、そこからオープンパネルが出る。スピナーと
  結果テキスト（一部のフィードが失敗した場合は両方の件数）がデータタブに出る。エクスポート（⌘E）も同様に、
  結果テキストがデータタブに出て終わる。
- インポート中はファイル ▸ インポート／エクスポートが無効になる。
- エクスポートの保存パネルが開いている間は、両方のボタンが無効になる。キャンセルすると（iOS ではパネルを下へスワイプしても）
  再び使えるようになり、結果テキストは出ず、次のエクスポートでもパネルが開く。
- 別のプロセスのせいでデータベースを読めない間にエクスポートすると、スピナーが出てウィンドウは固まらない。読めるようになると
  パネルが開く（その間にウィンドウを閉じていれば開かない）。仮のデータベースで、`keryx.db-shm` の 120〜127 バイト目（SQLite の WAL の
  ロック）に POSIX の書き込みロックをかけると（Python の `fcntl.lockf`）、この状態になる。`BEGIN EXCLUSIVE` ではならない。WAL モードでは
  読み取りを止めないためである。

### Keryx へ送られたリンク

URL の扱いは `SharedFeedUrlTest`、`AddFeedRequestsTest`、`IncomingLinkTest`（Android の振り分け）、
`AddFeedRequestOpenerTest`（要求のたびに Compose がダイアログを開き直すこと）、`AddFeedPreviewResolverTest`（サイトのフィードを探す処理）、
`AddFeedPreviewerTest`、`ShareExtensionSdkTest`（拡張での確定が選んだフィードを渡すこと。`appleTest`）、
`SharedLinkInboxTests`、`SharedSubscriptionApplierTests`、`AddFeedLinkDeliveryTests` がカバーする。経路そのものは実機などで確かめる。iOS（Simulator か実機）、macOS（Keryx が起動中の
場合と終了している場合の両方）、Android で確認する:

- Safari（Android ではブラウザー）から、フィードの URL と、フィードへのリンクを持つページを Keryx へ共有する。iOS と
  macOS では共有シートに「フィードを追加」が出てすぐにプレビューされる（ページではフィードが候補として出る）。購読すると
  購読を確定したと表示され、Keryx を前面に出すと（macOS で Keryx が起動中ならすぐに）フィードが「フォルダーなし」の末尾に
  追加される。Android では Keryx でダイアログがすぐに開く。
- iOS と macOS で、フィードのないサイトのページを共有する。共有シートがその旨を表示して「Keryx に送る」を出す。
  それを押して「完了」のあと Keryx を前面に出すと、URL が入った「フィードを追加」が開く。iPhone ではリーダーを表示中でも
  開く。共有シートでフィードを確定してから、Keryx を前面に出す前にそのフィードに届かなくする（ネットワークを切るか、
  ローカルのサーバーを止める）と、共有したリンクの入った「フィードを追加」が開く。
- 以下の項目では、iOS と macOS の「ページを共有する」は、「Keryx に送る」で渡すことを指す（フィードのないサイトの
  ページで出る）。
- URL が `!` や `.` で終わるページ（`https://example.com/news/wow!`）を共有する。その記号も付いたまま URL が入る。
- Keryx を開く前に 2 つのページを共有する。2 つ目だけが出て、次の起動やアクティブ化で再び出ることはない。
- iOS と macOS で、リンクのない普通のテキストを（メモなどから）共有する。拡張は送れるリンクがないと表示し、Keryx には
  何も出ない。ページを共有してからそうしたテキストを共有しても、ページが出る。
- iOS と macOS で、ページを共有してから、Keryx を前面に出す前に `feed:` リンクを開く。`feed:` リンクが出る。
- 「フィードを追加」を開いている間に共有すると、入力中の内容が置き換わる。初回セットアップ中に共有すると、セットアップが
  終わってからダイアログが出る。iOS で設定や「新規フォルダ」を開いている間に共有すると、そのシートを閉じてからダイアログが出る。
  通知センターやタグの色選択を開いている場合も同じ。
- `feed://example.com/feed` と `feed:https://example.com/feed` のリンクを開く（iOS と macOS は Safari、Android はブラウザー）。
  「フィードを追加」が `example.com/feed` と `https://example.com/feed` の入った状態で開く。
- 記事ページからフィードへのリンクが無いサイトの記事 URL を入力する。トップページや定番のフィードのパスで見つかった候補が出る。
  フィードがまったく無いサイトでは、フィードの形式を解析できないとではなく、フィードが見つからないことと、フィードの URL を
  入力することが表示される。
- 既存の経路（フィード一覧のメニュー、空の一覧のボタン、⌘N）でも「フィードを追加」が開く。開いている間に ⌘N を押しても
  入力は消えず、起動直後に ⌘N を押しても URL 欄からフォーカスが外れない。

### セットアップ中の終了

仮のデータディレクトリで起動し、セットアップ画面で何も選ばずに終了する。ディレクトリは、`AppDirs` の読み方に合わせて
プラットフォームごとに指定する。macOS アプリは `KERYX_DATA_DIR`、Linux は `XDG_DATA_HOME`、Windows は `APPDATA`（どちらの変数も
ホームより優先されるので、別のホームディレクトリでは分離されない）、macOS で動かすデスクトップ版は `-Duser.home`。設定でテーマを変えてから（macOS）、
ウィンドウの大きさを変えてから（デスクトップ）も試す。次の起動でもセットアップが出て、`local_settings.json` は存在しない。「ローカルのみで使う」を選んだあとは、ホーム画面が開く。

### （SwiftUI）小さな画面でのセットアップ

`SetupView` は内容が収まらないときにスクロールする。このレイアウトは実際のアプリでしか確認できない。
アプリを削除して再インストールし、初回セットアップを表示してから確認する:

- （iOS）iPhone SE（第 3 世代）の縦・横で、Dynamic Type を最大にし、英語と日本語で: 文言が「…」で
  省略されず折り返す。すべてのクラウドプロバイダーのボタンにスクロールで届く。画面の表示時にスクロール
  インジケーターが一瞬出る。
- （iOS）すべてが収まる大きな iPhone と iPad で: 内容が縦中央に置かれ、ドラッグしてもバウンス
  しない。
- （macOS）ウィンドウを最小まで縮める: 2 つの選択肢のカードが省略も切れもなく全体表示される。既定の
  ウィンドウサイズでは、接続中の表示かエラーがカードの下に出るまではスクロールしない。

### 本文を取得していない状態でクラウドストレージから離れる

各プラットフォームで、この端末が参加する前に、別の端末で記事をいくつか削除（キャッシュ削除）しておく。

- 設定 ▸ クラウド同期の「連携を解除」と、別のプロバイダーの選択で、本文がこの端末にない記事の件数と「先にダウンロード」が確認画面に出て、
  （電話でも）全文を読めること。キャンセルすると何も変わらないこと。
- 「先にダウンロード」で確認画面が閉じ、行に同期の進捗が出て、終わっても連携が続いていること。もう一度操作すると件数が出ないこと。
- 同期や更新の実行中は、ボタンが無効で、理由が書かれていること。（Compose）終わると有効になること。
- すべての本文が端末にあるときは、ボタンのない短い確認になること。

### Nextcloud

テスト用のサーバーだけを使う（実際のアカウントには接続しない）：公式の `nextcloud` Docker イメージを、OS が信頼する
証明書の HTTPS の後ろで動かす（[setup.ja.md](setup.ja.md) の「Nextcloud をローカルで試す」参照）。最新の安定版と、保守中の
最古の版の 2 つを用意する。

- **各プラットフォーム**（Windows、Linux、F-Droid 版を含む Android、macOS、iOS）：セットアップと設定 ▸ クラウド同期の両方から
  接続できる。アドレスの誤り、`http://` のアドレス、Nextcloud ではないサーバーで、ダイアログにそれぞれ専用のメッセージが出る。
  2 段階認証を有効にしたアカウントでも接続できる。サインイン待ちの間に中断できる（Apple ではサインインページも閉じる）。
  他のプロバイダーからの切り替え（切り替えを確認してからサーバーのダイアログが出て、それをキャンセルすれば元の接続が残る）と、
  再接続（保存済みのサーバーがダイアログの初期値になる）ができる。
- **2 台**で同時に編集して同期し、競合の再試行で収束する。
- **同期データのリセット**で、`Keryx` フォルダーに新しい世代の `keryx-sync.json` とベースが書かれ、古い世代の
  ファイルはそのまま残る。
- **連携の解除**で、サーバーの「設定 ▸ セキュリティ ▸ デバイスとセッション」からアプリパスワードが消える。
- **実機・実サーバーでしか確かめられない項目：**
  - iOS / macOS：コールバックスキームなしで開いた `ASWebAuthenticationSession` が、サインインの完了後に `cancel()` で閉じる。
  - Android：サインインの後、起動 intent によって Custom Tab が閉じ、アプリが前面に戻る。バックグラウンドからの起動制限で
    それが妨げられても、利用者が手で戻れば接続は完了する（アプリはポーリングでサインインを知る）。
  - 上書きの `PUT` と `MOVE` の応答に `OC-ETag` / `ETag` が付く（付かないとアップロードが "Missing ETag" で失敗する）。
  - iOS と macOS 15 以降：LAN 内の HTTPS サーバーに接続すると、英語・日本語の説明文付きでローカルネットワーク利用の許可
    ダイアログが出る。ビルドした `.app` の `Info.plist` に `NSLocalNetworkUsageDescription` が、`ja.lproj/InfoPlist.strings`
    に日本語の説明文が入っている。

### アプリ内アップデート

`canInstallAndroidApkUpdate` と純粋な状態機械の関数群より先は何も自動テストで検証していない
（上記「既知の未カバー範囲」参照）——自己置換／インストーラー経路はすべて実際にパッケージ化した
ビルドが必要になる。`./gradlew :composeApp:createDistributable` でビルドし（`:run` は
`jpackage.app-path` が存在せず常に開発用インストールとして扱われるため不可——
`InstallLocation.desktop.kt` を参照）、パッケージ化されたアプリを起動する。開発者本人が普段使って
いる既存のインストール先ではなく、必ず**複製したコピー**に対して行うこと——各プラットフォームで
最初に自己置換を試す際は、ロールバック経路にバグがあってインストール先を壊してしまう場合に備える。

- **macOS**: 旧バージョンを起動し、トレイまたは Updates タブからダウンロードを開始、検証を経て
  「インストール準備完了」に達したらインストールする。アプリが新バージョンで再起動すること、
  新しい `.app` に対する `xattr -l` が `com.apple.quarantine` を示さないこと（このアプリ自身が
  ファイルを書き込んでいるため——`background-update.ja.md` の「アプリ内アップデート」を参照）、
  旧 `.app` が跡形もなく消えていること（`.old` ディレクトリが隣に残っていないこと）を確認する。
  そのうえで差し替わったバンドル自体も確認する。以下はどのプラットフォームの自動テストからも
  到達できず、しかも「再起動した」ことからは何も導けない項目である:
  - 再起動した `.app` に対する `codesign --verify --strict --deep` が通り、`codesign -dv` が
    ダウンロードした資産と同じ `flags=`／`hashes=13+N` を報告すること——バンドルは正常に再起動しても
    エンタイトルメントやシールを失っていることがある（[build.ja.md](build.ja.md) 参照）。
  - `find <app>/Contents/runtime -type l | wc -l` が 0 でないこと。つまり同梱 JDK の `legal/` の
    symlink が書庫の往復をリンクとして通り抜けていること。ここが退行すると「インストールが失敗した」
    としか現れず、原因を名指しするものが何も残らない。
  - インストール先を**別ボリューム**（RAM ディスク——`hdiutil attach -nomount ram://…`——または
    スクラッチの APFS ボリューム）に置いてもう一度実行し、ボリューム跨ぎのステージングコピー
    （`FileSystemExtras.copyTree`）を実際に通すこと。既定の `~/Library/Caches` ＋ `/Applications`
    の構成は常に同一ボリュームなので、通常の実行ではこのコードに一度も入らない。
- **Windows（MSI インストール済み）**: 同じ流れ。UAC 昇格プロンプトが一度だけ出ること、アプリが
  同じインストール先から新バージョンで再起動すること、UAC を拒否した場合（またはアップグレードが
  それ以外の理由で失敗した場合）でも、何も起動していない状態にはならず元の動いていたインストールが
  再起動されることを確認する。
- **Windows / Linux（portable ZIP）**: macOS と同じ自己置換の流れ。再起動したアプリが同じ
  ディレクトリから動くこと、`.new`/`.old` の兄弟ディレクトリが残らないことを確認する。
- **Linux（deb/rpm）**: Updates タブがダウンロードを提示せずリリースページへのリンクにフォールバック
  すること、トレイ／Help の項目（「新しいバージョンがあります」）がダウンロードの提示やブラウザ起動では
  なく、そのタブを開いて再確認することを確認する——`updatePlan` は `LINUX_PACKAGE` に対して常に
  `OpenReleasePage` を返す。
- **トレイ／Help のアップデート項目（全デスクトッププラットフォーム）**: ウィンドウをトレイに隠した
  状態で、最新版・確認の失敗（ネットワーク切断）・このインストールでは適用できないアップデート
  （deb/rpm、またはトランスロケートされた macOS の `.app`）・インストール可能なアップデートの各結果に
  ついてトレイのアップデート項目をクリックする。毎回ウィンドウが前面に出て設定 ▸ アップデートが開き、
  結果（最新版／再試行付きのエラー／リリースページへのリンク／ダウンロードの進捗）がタブ内に表示される
  こと——タブ自身の「アップデートを確認」を押した後と全く同じであり、それ以外（ダイアログやブラウザ）は
  何も出ないことを確認する。この経路でタブを開いても 2 本目の確認が始まらない（「確認中…」は 1 回だけ）
  こと。
- **Android**: `github` flavor の APK をサイドロードし（`build.ja.md` の flavor 分割を参照）、
  ダウンロードとインストールを行い、OS 自身のインストール確認ダイアログが出てその場でアプリが
  更新されることを確認する。別途、`play` flavor の APK をサイドロードし、Updates タブが一切
  ダウンロードを提示しないことを確認する（`canInstallAndroidApkUpdate` は `REQUEST_INSTALL_PACKAGES`
  を要求するが、これを宣言しているのは `github` のマニフェストだけ）。`fdroid` flavor のビルドは
  さらに一歩進む —— 設定に Updates カテゴリ自体が無く、クラウドプロバイダーに Google Drive も無い
  （Dropbox・OneDrive・ローカルのみはある）。「提供元不明のアプリ」が
  まだ許可されていない場合、インストールをクリックするとセッションではなくこのシステム設定画面が
  開くこと、許可せずに戻ってきても Updates タブが固まらず「インストール準備完了」のままであることを
  確認する。サイドロードする APK と更新先のリリースは**同じ鍵**で署名されている必要がある（そうでないと
  Android が上書きを許さない）ため、どちら側も debug ビルドで代用できず、確認後に
  `installGithubDebug` へ戻るには先に `./gradlew :androidApp:uninstallGithubDebug` が必要
  （[setup.ja.md](setup.ja.md) の「よくある問題」参照）。同じ理由で、ローカルに
  `android.upload.keystore.*` を設定している場合（`build.ja.md` の「Google Play への公開」参照）は、
  上記の `github`/`play` 両 flavor のサイドロードを同じ端末に続けて行えない —— 両 flavor の
  `applicationId` は同じ `works.merc.keryx` なので、`play` 側は `github` 側とは異なる署名証明書を
  持つことになり、2 つ目のインストールが更新の衝突として失敗する。片方をアンインストールしてから
  もう片方をサイドロードするか、端末（プロファイル）を分けること。
- **各プラットフォームの失敗経路**: ダウンロード途中でキャンセルする（`Failed` ではなく
  `Available` に戻り、`.part` ファイルも消えていること）；ダウンロード中にネットワークを切断する
  （`Failed` になり再試行アクションが出ること）；ダウンロード開始前にディスクを満杯にする
  （事前の空き容量チェックが 1 バイトも書き込む前に拒否すること）。デスクトップでは、
  「インストール準備完了」からインストールをクリックする前にアプリを強制終了し再起動した場合、
  次回チェックで古い `Ready` を再開するのではなく同じバージョンが再び `Available` として
  提示されることを確認する。
