# アプリアーキテクチャ

[English](app-architecture.md)

## 設計方針

- レイヤードアーキテクチャ（UI → ViewModel → Repository → DataSource）
- Koin で依存性注入、androidx.lifecycle ViewModel で状態管理
- SQLDelight でローカル DB を型安全に管理
- 同期処理は Repository 層に閉じ込め、UI 層は同期の存在を意識しない
- 共有のプラットフォーム抽象は `commonMain` で宣言し、可能な場合は `jvmCommonMain` に実装する。
  それ以外はターゲットごとのソースセット（`desktopMain` / `androidMain`）に実装する。
- UI フレームワークに依存しないコードは `:shared` モジュールに、Compose UI は `:composeApp` に置く（下記「ディレクトリー構成」参照）。

## ディレクトリー構成

コードは次の Gradle モジュールに分かれている。いずれもパッケージルート `works.merc.keryx.app` と同じソースセット名を共有するので、
以下のツリーはそれらの `src/` を合わせたものである。表とツリーに挙げるファイル名は抜粋で、すべてではない：

| モジュール | 内容 |
| --- | --- |
| `:shared` | UI フレームワークに依存しないものすべて：`core/`・`data/`・`domain/`・`presentation/`（すべての UI が共有する画面の state holder。例：`HomeViewModel`）・`LaunchArg.kt`、SQLDelight スキーマ（`commonMain/sqldelight/`）、`di/SharedModule.kt`（`sharedModule`、任意の `updateModule`、および `presentationModule`——共有の画面 state holder。`:composeApp` の `appModule` と Apple アプリの `KeryxSdk` の両方が組み込む）と `di/HttpClientFactory.kt`、Compose に依存しない `platform/` の expect（AppDirs, BrowserOpener, ContentDigest, DatabaseFile, DatabaseMerger, FileSystemExtras, Gzip, InstallLocation, NetworkConditionMonitor, PlatformOs, SecureRandom, SelfUpdateCheck, Sha1, Sha256, TransportConnections, ZipExtractor）とその desktop/Android/Apple の actual、および `FileIO`（kotlinx-io 実装。expect なし）、`jvmCommonMain` のすべて、生成される `BuildConfig`/`DesktopBuildConfig`。Compose・Compose Resources・AWT/Swing・Android の UI API を参照してはならない——ネイティブ Apple アプリもこれを利用する（「Apple ネイティブアプリ（SwiftUI）」参照）。 |
| `:composeApp` | desktop と Android 向けの Compose UI：`ui/`、`App.kt`、`di/AppModule.kt`（`:shared` のモジュールを取り込む `appModule` と `expect val platformModule`）、Compose の型を使う `platform/` の expect、`composeResources/`、desktop アプリの外殻（`main.kt`、トレイ、アプリメニュー、トークンストレージ、アプリ内アップデートのインストーラ、Linux D-Bus）。`:shared` に `api` で依存する。 |
| `:androidApp` | Android アプリケーション（マニフェスト、`MainActivity`、`KeryxApplication`）——下記参照。 |
| `:androidGms` | Google Play 開発者サービスに依存するものすべて —— Android の Google Drive（`PlayServicesGoogleDriveAuth.kt`、`PlayServicesGoogleDriveBackend`）。`fdroid` flavor がこれを外せるよう独立したモジュールにしてある。依存するのは `:androidApp` の `github` と `play` flavor だけ —— 下記参照。 |
| `:testing` | 両モジュールのテストが使うテスト専用ヘルパー（`DbTestSupport`、`CloudTestSupport`、`FakeNotificationMessages`、トークンストレージの fake）。main のソースからは決して依存しない。 |

テストはテスト対象のコードと同じモジュールに置く：`shared/src/{commonTest,desktopTest,appleTest,macosTest,androidDeviceTest}`
と `composeApp/src/{commonTest,desktopTest,androidDeviceTest}`。`appleTest`/`macosTest` は Apple の actual を
検証する——下記「`:shared` の Apple ターゲット」参照。

```text
{shared,composeApp}/src/
  commonMain/kotlin/works/merc/keryx/app/
    core/      Constants, Result, KeryxException, ArticleFilter, AppNotification, Clock, DateTimeParser, CloudStorageAvailability(expect),
               AppInfo, Cancellation, CloudBackupPath, DbFlag, HtmlText, Log, NetworkCondition, NotificationText, SearchQuery, SemVer,
               SqliteFile, UntrustedText, UpdateDistribution
    data/local/   DatabaseDriverFactory(expect), FtsManager, FtsSearch, LocalSettings(Store)
    data/remote/  FeedFetcher, FeedParser, FeedDiscovery, FaviconResolver, UrlResolver, FeedModels, UpdateDownloader, ReleaseFeedSource（アプリ内アップデート——後述の「アプリ内アップデート」参照）
    data/cloud/   CloudStorage, CloudAuthManager, DropboxStorage, DropboxAuthManager, GoogleDriveStorage, GoogleDriveAuthManager, OneDriveStorage, OneDriveAuthManager, Pkce, TokenStorage, OAuthTokens, CloudCredentials (+ AppPasswordCredentials, CloudCredentialsSerializer),
                  CloudFileTransfer, SecretStoreTokenStorage
    data/cloud/nextcloud/  NextcloudStorage（WebDAV）, NextcloudLoginFlow（Login Flow v2）, NextcloudServerProbe（status.php）, normalizeNextcloudUrl, revokeNextcloudAppPassword — sync-architecture.ja.md の「Nextcloud（Login Flow v2）」参照
    data/opml/    OpmlCodec
    domain/       Feed/Article/Tag/Settings/SyncRepository, OpmlImporter, CloudSession, NotificationCenter, MergeSql, MergeFailureClassifier, MergeSchema, IdGenerator, V2IdentitySql（同期マージの同一性ステップ: 同一のタグ/フォルダーの行をすべて正準 id へ移す）, TagFolderIdRekey（`KERYX_SCHEMA_CALLBACKS`: v2→v3 でタグ/フォルダーを名前から導かれる id へ振り直す。各プラットフォームのデータベースドライバーと `DatabaseMerger` が実行する）, FeedIdentitySql（同期マージとリダイレクトの統合のフィード/記事の同一性の処理: 1 つの同一性のフィードとその記事をすべて正規の id へ移す）, RowFold（転送ファイルの畳み込みと同一性の処理が共有する畳み込みの規則）、SendLimits（同期ファイルの大きさの上限）, BodyUploader / BodyFetcher（本文ファイル。sync-architecture.ja.md の「本文」参照）, IdRemapSql/IdRemaps（タグ・フォルダー・フィード・記事 id の振り直し——後述の「id の振り直し」を参照）, CloudConnectFlow, OAuthConnectFlow, OAuthRedirectTransport（interface + CustomUri）, AuthorizationLauncher（interface + schemeOf。`OAuthConnectFlow` が認可 URL をどう開くか——デスクトップ/Android は既定でシステムのブラウザ、Apple アプリは Swift に委ねる。下記「KeryxSdk」参照）, LoginPageLauncher（インターフェース + BrowserLoginPageLauncher — Nextcloud の Login Flow v2 がサインインページを表示し、そこから戻る方法）, OAuthCallbackParams, OAuthUriParser（parseOAuthUri。すべての `keryx://`・ループバックのリダイレクト処理が共有）, StartupMaintenanceTasks（runStartupMaintenance/checkForUpdateAndNotify/maybeRebuildFtsIndex）, BackgroundRefreshLoop（backgroundUpdateLoop——デスクトップ版自身のポーリングループ。Apple 版の `KeryxSdk.startMaintenance()` も使う。Android は `WorkManager` でスケジュールするため、これに相当するものはない）, RefreshCycleRunner（すべての更新経路が共有する 更新 → 通知 → 同期 のサイクル）, NetworkUsagePolicy（現在の回線でどの自動通信を許可するか——sync-architecture.ja.md の「ネットワークゲート」参照）, UpdateChecker/UpdateRepository/UpdateAsset/UpdateInstallPolicy/UpdateInstaller（expect 相当の interface）/AvailableUpdate/UpdateState（アプリ内アップデート——下記「アプリ内アップデート」参照）
    di/           SharedModule（sharedModule + updateModule + presentationModule）・HttpClientFactory・CloudPlatformModule（各プラットフォームのモジュールが使うクラウドプロバイダーの DI 配線——cloudSessionSingles と各プロバイダーの組み立て）［:shared］、AppModule（+ expect platformModule）と ImageLoaderSetup［:composeApp］
    presentation/ ［:shared］すべての UI が共有する、UI フレームワーク非依存の画面状態：home/（HomeViewModel——ホーム画面の
                  フィルタ・選択・記事リスト・検索・未読のみ・新着の状態と操作。ArticleContentCache、HomeRefreshController、
                  NewArticleTracking、NewArticleTracker。FeedListExpansion——フォルダ・タグの開閉状態（端末ローカルに永続化）。NameOrdinals——同名のタグ/フォルダーを見分ける「(2)」の序数（`tagFolderLabels`）。両 UI のために 1 か所で決める。IdRemapping——マージが振り直したタグ・フォルダー・フィードの id へ、`HomeViewModel` が保持するすべての id を移す。
                  SelectionReadIntents——選択した記事の本文の読み込み中に行った、既読・未読の明示的な操作の記録（その選択の
                  暗黙の既読より優先させるため）。FeedListModel——FeedListRowSelection とフィードリストの並び・グループ化の規則。
                  ArticleListModel。ReaderPaging——リーダーのページャのページ／選択の規則。ReaderContent——単一（非ページャ）のリーダーが表示するもの
                  （none / header-first / full）と、選択ごとの操作がすべて対象にする選択行。両 UI が同じ判断を使う。AddFeedController——購読追加ダイアログの
                  ステートマシン。HomeShortcuts——論理キーに対するキーボードショートカットの対応表。NotificationAlerts——キューを持たない一時的な
                  サーフェス（Android のフォアグラウンド Snackbar など）に、まだ知らせていない警告・エラーが
                  あるかどうか。NameValidation——フォルダ・タグの新規作成/リネームダイアログが共有する
                  重複名チェック。FeedListDrag——DropBoundary/FeedListDropIndex/buildFeedListDropIndex/
                  resolveFeedListDropAction/resolveFeedListDropHighlight。フィードリストのドラッグ＆
                  ドロップにおけるドロップ先の判定で、Compose と Apple アプリが共有する。TagColors——
                  TAG_COLOR_PALETTE。タグの色選択が共有する 8 色のパレット）、article/（ArticleWebViewHtml——
                  リーダーの HTML 文書・CSP・テーマ CSS。ReaderScrollRestoration——文書を読み込み直した後に
                  リーダーがどこまでスクロールして戻すか。Compose と SwiftUI の両リーダーが従う唯一の規則）、startup/（AppStartup——データベースを開き、Home の
                  準備を UI スレッドの外で行う。下記「起動」参照。StartupFailureKind）、setup/（SetupController——ローカルのみかクラウド
                  プロバイダーかを選び、接続フローから初回同期までを走らせる）、settings/（CloudSyncController——
                  接続・切断・切り替え・再接続・リセット・今すぐ同期と `canSyncNow`。接続中のプロバイダは
                  `cloudStorageType` が変わるたびに読み直すので、セットアップでの接続も反映される。これは
                  すべての「今すぐ同期」経路が共有する唯一の ManualSync（`canSyncNow`/`connected`/`disabledByAuth`/`syncNow()`/`runs`）でもあり、
                  Home のツールバーのボタンとフィードメニュー（`HomeViewModel.sync()`/`canSyncNow`/`cloudConnected`/`syncDisabledByAuth` 経由。
                  `runs` の各イベントで既読状態ピンを刈り込み直す）とクラウド同期タブが使う。PreferencesController——
                  `LocalSettings` と `global_settings` への型付き setter。OpmlTransfer——OPML 文書自体の
                  組み立て・解析。ファイルの選択は各 UI が担当。OpmlOpenHandler（requestOpenedOpmlImport——アプリで開かれた
                  `.opml` ファイルは、どのプラットフォームでもインポートを*要求*するだけで、Home の表示中に
                  設定 ▸ データが実行する。通知センターには何も出さない）。OpmlTransferController——全経路・全 UI が
                  共有する唯一の OPML の busy・直近の結果・保留中の要求（`OpmlRequest`）。ファイルメニューは
                  `request` するだけで、設定 ▸ データがその要求を実行し（`consumeRequest`。何も実行中でない
                  ときだけ渡す）、結果はデータタブが表示するまで保持される。インポートはアプリのスコープで動くので、
                  どの UI から始めたものも `KeryxSdk.close()` が待ち合わせ、キャンセルする。インポートの経路——`importDocument`、
                  Compose のファイル選択、SwiftUI のパネルと開かれたファイルの経路——はすべて `importBegun` で終わる。
                  これは `tryBegin` で確保済みのインポートを実行し、必ず `finish` する（キャンセル時は結果なし）唯一の処理）、menu/（MenuUiState + computeMenuUiState——
                  メニューの各動的項目の有効・チェック状態。Compose 独自の `Screen` 型ではなく、素の
                  `onHome: Boolean` を受け取る）、Formatting（formatTimestamp、articleMetaText——
                  リーダーの「著者・日付」のメタ行。Compose の 3 ペイン版リーダーと Apple アプリ自身の
                  リーダーが共有）、RelativeTime（relativeTimeOf——タイムスタンプの経過時間を
                  now/minutes/hours/days/absolute に振り分ける。両アプリの通知センターの行が共有）、
                  ManualSync（Home と設定の両方が依存する「今すぐ同期」の契約。実装は
                  `settings/CloudSyncController`）、DerivedStateFlow（読むたびに他の StateFlow から計算する読み取り専用の
                  StateFlow。入力とずれた値が観測されることがない。HomeViewModel・CloudSyncController・OpmlTransferController が使う）。
                  ペイン構成・フォーカス・幅は UI ごと
                  （`ui/home/HomeLayoutViewModel`）
    platform/     AppDirs, FileIO（kotlinx-io 実装。expect なし）, BrowserOpener, FilePicker, DatabaseMerger, TransportConnections, DatabaseFile, InstallLocation, FileSystemExtras, ZipExtractor,
                  BackHandler, ClipboardEntries, ContentDigest, CursorIcons, FileSelector, Gzip, NativeMenu, NativeWebViewAccessibility,
                  NativeWebViewScroll, NativeWebViewScrollbar, NativeWebViewSupport, NativeWebViewVisibility, NetworkConditionMonitor, NotificationPermission, PlatformOs, PlatformScrollbar,
                  ReaderWebViewFactory, SelfUpdateCheck, Sha1, WindowChrome, WindowDragArea（大半が expect 宣言。InstallLocation.kt は既に唯一の `expect fun` をプレーンなデータ型と同居させている——下記「Android」の `ScrollIndicatorOverlay.kt`／`ScrollIndicatorGeometry.kt` も参照。こちらは同じディレクトリに置かれているだけの、自身の expect を持たないプラットフォーム非依存の共有 Compose コード）
    ui/           theme/, navigation/（Navigator、SettingsOpenRequests——設定を開くすべての経路が通る唯一の
                  窓口。Setup 中の要求は Home が表示されるまで保留する）, setup/, home/（アダプティブな1/2/3ペインレイアウト + 検索 +
                  通知センター）, article/, settings/, i18n/, common/（KeryxTextField/KeryxDialogs/
                  KeryxIcons/FlatButtons/FlatToggles/SegmentedControl/KeryxSearchBar/… — expect/actual
                  分割された、全ペイン共通のプレーンな M3 見た目のコンポーネント）, menu/（MenuController）
    LaunchArg.kt  起動時の引数（`keryx://` URI か `.opml` パスか）を分類する — プラットフォーム非依存、パッケージ直下
  commonMain/sqldelight/works/merc/keryx/app/data/local/db/  *.sq（スキーマとクエリ）, *.sqm（マイグレーション）
  commonMain/composeResources/  values/strings.xml（英語、デフォルト/フォールバック）,
    values-ja/strings.xml（日本語、同じキー集合）, drawable/（アイコンは SVG ではなく Android
    Vector Drawable XML — Compose Multiplatform の SVG デコーダはデスクトップ/iOS 専用で Android では
    実行時にクラッシュするため。VectorDrawable XML は `painterResource` が全ターゲットで描画できる唯一の
    *ベクター*形式——ビットマップ資産（`app_icon.png`、トレイの PNG 群）は対象外）
    クラウド連携先（Dropbox、OneDrive、Google Drive、Nextcloud）には、どこにもアイコンやロゴを使わない。セットアップと設定 ▸
    クラウド同期では、Apple アプリを含む全プラットフォームで名前の文字だけで示す。OneDrive のアイコンは Microsoft が
    別途ライセンスしており（Microsoft 365 Trademark Guidelines）、どの連携先も許可なく認めている文字での表記に揃えると、
    見た目も揃うため。
  jvmCommonMain/kotlin/…/  デスクトップと Android の両方が共有する actual（どちらのプラットフォーム
    API にも依存しない）: Gzip, Sha1, Sha256, SecureRandom（secureRandomBytes）, ContentDigest, FileTokenStorage,
    AppInfo（共有生成 BuildConfig を読むだけ）, FileSystemExtras,
    ZipExtractor（アプリ内アップデート——下記「アプリ内アップデート」参照）
  desktopMain/kotlin/…/  main.kt（起動処理の各段階は DesktopStartup・LaunchArgDispatcher・ActivationRequests・MainWindowSupport に分けてある）+ StartupTasks.kt（runStartupTasks/handleOpenedOpmlFile というデスクトップ固有のオーケストレーションのみ。実際のメンテナンス処理と定期ループはどちらも commonMain の StartupMaintenanceTasks/BackgroundRefreshLoop にある）+ jvmCommonMain がカバーしない `platform/` expect の actual（例: AppDirs, FilePicker, DatabaseMerger, TransportConnections, DatabaseFile, PlatformModule, InstallLocation, PlatformScrollbar, BackHandler, ClipboardEntries, CursorIcons, NotificationPermission, NativeMenu, SelfUpdateCheck, WindowChrome、および WebView をホストする一群 NativeWebViewSupport/NativeWebViewScrollbar/NativeWebViewAccessibility/NativeWebViewVisibility/NativeWebViewScroll/ReaderWebViewFactory。最後の 2 つはデスクトップでは何もしない／ライブラリ既定の factory を使う。下記「Article Reader」を参照）+ LoopbackRedirectTransport, SingleInstanceCoordinator, UriSchemeRegistration + LinuxUriSchemeRegistrar + LinuxOpmlAssociationRegistrar, TokenStorage 実装（KeyringTokenStorage/SecurityCliTokenStorage/LibSecretTokenStorage——3つとも commonMain の SecretStoreTokenStorage の outcome 合成ロジックを使う。SecurityCliTokenStorage は、そのバックエンド SecurityKeychainStore をメモリ内キャッシュで包む形で使う）, DesktopOs（isMacOs/isWindows/isLinux/isSnap/isTouchPrimary=false/hasNativeAppMenu=true/hasSystemTray=true）, DesktopLookAndFeel（Swing L&F: Linux は FlatLaf。テキストアンチエイリアスヒントの正規化も担う——hint が存在しない場合、DEFAULT、OFF のいずれでもグレースケールアンチエイリアスに解決され、Swing 面のテキストが Compose 描画部と並んだ際にジャギーにならない）。さらに、`expect` を持たないパッケージルート直下のデスクトップ専用クラスとして: IconBadge（Dock/タスクバー/ウインドウアイコンの未読件数バッジ——external-spec.ja.md §7 参照）、MacActivationPolicy（生の `objc_msgSend` 呼び出し——known-issues.ja.md の「macOS: 通知バナーをクリックしてもトレイに収納中のウインドウが復元されない」内「本当の修正に必要なこと」参照）、WindowStatePersistence、UpdateMenuActions（onUpdateMenuItemClicked——トレイとメニューバーの更新項目に共通のクリックハンドラ）、DesktopShell（main.kt が使うウインドウの前面化・フォーカス、Dock アイコン、`java.awt.Desktop` ハンドラの補助関数）
    tray/      KeryxTray（プラットフォーム分岐）, MacTray, LinuxTray, WindowsTray +
               StatusNotifierItem/dbusmenu の D-Bus オブジェクト、TrayActionPolicy（トレイのアイコン/
               メニューのクリックと更新項目が何をするかの純粋な判定）、TrayMenuModel（トレイメニューの
               `@Composable` を含まない純粋なモデル）、UpdateMenuEntry（トレイと Help メニューが共有する
               唯一の更新項目——ラベルと、TrayActionPolicy の updateMenuAction から導く有効/無効）
    appmenu/   KDE Global Menu / D-Bus アプリケーションメニュー連携（AppMenuBarHost, AppMenuConnection,
               AppMenuDBusMenu, AppMenuRegistrar）— external-spec.ja.md §9 参照
    platform/update/  DesktopUpdateInstaller, UpdateScriptWriter（純粋な自己置換／msiexec スクリプトのテンプレート）, ProcessLauncher/RealProcessLauncher（テストがフェイクに差し替える detached 起動のシーム）, ArchiveExtractor（macOS は DittoArchiveExtractor——署名済みバンドルが自身の symlink を封印しているため。それ以外はインプロセスの InProcessArchiveExtractor）, CodeSigningVerifier/RealCodeSigningVerifier（`codesign --verify` のシーム）
  androidMain/composeResources/drawable/  Android の `KeryxIcons` actual 自身のアイコンセット
    — Material Symbols Outlined（Apache-2.0）のベクター drawable — 下記「アイコンセット」参照
  androidMain/kotlin/…/  jvmCommonMain がカバーしない expect の actual: DatabaseDriverFactory（バンドル
    SQLite、後述）, DatabaseFile（`databaseFilePath()` — `Context.getDatabasePath` で、
    AppDirs.appDataDir()/`Context.filesDir` とは別ディレクトリになる。db-schema.ja.md 参照）,
    InstallLocation（常に ANDROID_SIDELOADED か ANDROID_STORE のどちらか——下記「アプリ内アップデート」
    参照）,
    PlatformScrollbar（`VerticalScrollbarIfNeeded` — `ScrollableState` と 2 つの inset コールバック
    （`trackStartInsetPx`／`trackEndInsetPx`）を commonMain の `platform/ScrollIndicatorOverlay.kt` の
    `ScrollIndicatorOverlay` に渡すだけの薄い actual 2 本。デスクトップのドラッグ可能な
    `VerticalScrollbar` ではなく、非操作でフェードするオーバーレイ・スクロールインジケーター。契約の
    全体は `ui-guidelines` スキルの「Scroll indicators」参照。そのオーバーレイの thumb 比率計算を担う
    `platform/ScrollIndicatorGeometry.kt` の純粋関数群（`scrollIndicatorLengthFraction`／
    `scrollIndicatorStartFraction`／`minLengthFraction`——それぞれの役割は `testing.ja.md` 参照）は、
    デスクトップからは一切呼ばれないのに commonMain に置かれている——理由は下記
    `canInstallAndroidApkUpdate` と同じ。つまみの位置・長さは、`LazyListState` の**画面内に見えている**
    アイテムの平均サイズから導く推定値であるため、行の高さが不揃いなリスト（`FeedListPane` の
    スティッキーヘッダー／フォルダーヘッダー／区切り線／フィード行の混在）ではスクロールに伴って
    どの行が画面に入るかでつまみの長さがわずかに揺れる——Android 自身の一覧が使うのと同じ推定であり、
    理由も同じ: これは非操作のインジケーターであって正確な位置指示ではないため受け入れる）,
    NativeWebViewScroll（リーダーのスクロール位置とユーザー自身の入力を `android.webkit.WebView` 自身の
    リスナーで受け取り、TalkBack のタッチ探索が有効かどうかも返す）, ReaderWebViewFactory（レンダラー
    プロセスが落ちても生き残る `WebView` のサブクラス。どちらも下記「Article Reader」を参照）,
    AppDirs/BrowserOpener/ClipboardEntries（AndroidAppContext 経由 — KeryxApplication.onCreate
    で一度だけ設定される静的 Context ホルダ。再開中の Activity も弱参照で追跡しており、BrowserOpener は
    http(s) リンクの Custom Tab（androidx.browser）を application context ではなくその Activity から
    起動する。起動方法の判定自体は commonMain の純粋関数 `browserLaunchKind`）, PlatformModule（Ktor OkHttp エンジン、Dropbox/OneDrive/Nextcloud
    プロバイダに加え、アプリが `AndroidGoogleDriveBackend` を登録していて Play 開発者サービスが使える
    端末では Google Drive も登録した CloudSession — 下記 Provider/DI 参照。加えて AndroidNotificationSink、[background-update.ja.md](background-update.ja.md) 参照）,
    CloudStorageAvailability（Dropbox/OneDrive は BuildConfig のキーを見る。Nextcloud はキーが不要で、F-Droid 版を含め
    常に利用できる。Google Drive は
    ビルド時のクライアント ID ではなく Play 開発者サービス経由のため、プロセスごとに一度だけ
    `AndroidGoogleDriveBackend.isAvailable`（`:androidGms` の `GoogleApiAvailability`。バックエンド未登録
    なら利用不可）で判定する — sync-architecture.ja.md の「Android での Google Drive」参照）,
    KeryxTextField/KeryxAlertDialog/KeryxIcons/FlatButtons/FlatToggles/
    SegmentedControl（素の M3。後の4つも同様に `expect`/`actual` 分割されており、Android 側は
    Material Symbols（アイコン）や M3 の `Button`/`FilledTonalButton`/`TextButton`/`Switch`/
    `Checkbox`/`SingleChoiceSegmentedButtonRow`+`SegmentedButton`/`FilterChip`（コンポーネント）を
    そのまま使う — 詳細は下記「アイコンセット」参照）,
    KeryxTabDialog（ほぼ全画面のモーダル `Dialog`。エッジツーエッジ対応で safe-drawing padding 済み。
    タブ行は持たず、Android 自身の設定の作法に従う: M3 `ListItem`（アイコン＋名前）のカテゴリ一覧で、
    行から各カテゴリを詳細画面として開く。どちらの画面も本物の M3 `TopAppBar` を載せる — 一覧では
    戻る矢印＋画面名、詳細ではカテゴリ名。選択が `null` なら一覧で、矢印とシステムの戻る（ダイアログ内の
    `BackHandler`）は 1 つの戻る処理 `goBackInTabDialog` を共有する — 詳細 → 一覧、一覧 → 閉じる。
    デスクトップのタブバーとは異なる — 詳細は `ui-guidelines` スキル参照）,
    PlatformTheme（`platformShapes` は M3 既定の `Shapes()`、`ProvidePlatformInteraction` は
    no-op — `LocalIndication`/`LocalRippleConfiguration` を M3 既定のままにすることで、あらゆる
    `clickable` と M3 部品が本物のリップルを持つようになる。external-spec.ja.md の「UI 方針」参照）、
    `ui/home/ListRowChrome.kt` の `listRowSurface`（`expect`/`actual` ではなく単一の commonMain 関数——
    両 `ListRowKind` で同じ 12dp インセットを `listRowHorizontalMargin()` で共有（`isTouchPrimary` で
    分岐: タッチ 12dp / マウス 8dp。タッチ側は M3 の `NavigationDrawerItemDefaults.ItemPadding` と一致）
    — し、`listRowShape(kind)` でクリップ形状を決める: `ListItem` 行は常に角丸長方形、`NavItem`
    行も `PaneLayout.Triple` の常設サイドバーペインとして描画されている間（記事一覧の隣に
    並ぶので、2 つが 1 つのデザインに見える）は同じ形。実際にフィード一覧のナビゲーション
    ドロワーの中身として描画されているときだけ（`LocalFeedListInDrawer`、`FeedListPane` 自身の
    `onSelectionAdvance` の非 null 性から提供される）`NavigationDrawerItem` 風のピルになる。
    選択色は `rowSelectionColors()` の
    `secondaryContainer`/`onSecondaryContainer` で、どのペインがキーボードフォーカスを持つかに
    関わらず同じ値を使う（ペインフォーカスは代わりに `RowSelectionColors.paneFocus` の
    `PaneFocusIndication.Ring` による `secondary` の輪郭線で表し、`ListRowSelection.kt` の
    `listRowOutline` が描く — 詳細は同ファイル自身の KDoc）、TooltipIconButton/ToolbarIconGroup/FlatTooltipContent
    （それぞれ、独自のネイティブな長押しトリガーを持つ `TooltipBox` の中に置いた M3 自身の
    アイコンボタン群 — どれを使うかは `IconButtonKind` が決める: `IconButton`（`Standard`）、
    `FilledIconButton`（`Primary`）、`OutlinedIconButton`（`Secondary`）、`errorContainer` に
    塗り替えた `FilledTonalIconButton`（`Destructive`）、
    デスクトップの macOS ツールバー風カプセルの代わりの装飾なし `Row`、M3 自身の `PlainTooltip`）、
    KeryxRaisedSurface（デスクトップのヘアライン枠フラットカードの代わりに、明確に色調の異なる
    `colorScheme.surfaceContainerHigh` トーナルコンテナ）、KeryxBadgedIcon（デスクトップの
    自作ピルの代わりに M3 自身の `BadgedBox`/`Badge` — ドロワーボタンの通知件数が使用）,
    KeryxSettingRow（行全体がタップ対象になる本物の M3 `ListItem` — `SettingsComponents.kt` の
    `LinkRow`/`ActionLinkRow`/`SwitchRow` を支える）, KeryxAnchoredPanel（本物の M3
    `ModalBottomSheet` — `NotificationCenterRow` の通知パネルと `TagColorPickerPopup` を
    支える。単なる作法の一致ではなく必須の対応でもある — 素の `Popup` のままだと、デスクトップの
    ヘビーウェイト WebView が素の Compose オーバーレイの手前に来るのと同じ理由で、記事リーダーの
    `WebView` の背後に隠れてしまう。下記「Article Reader」参照）, KeryxPaneTopBar（本物の M3
    `TopAppBar` — 3ペインそれぞれ自身のヘッダー行を支え、アプリ全体で共有される単一のバーでは
    ない）,
    DatabaseMerger/TransportConnections（専用の `io.requery.android.database.sqlite.SQLiteDatabase`
    接続に対する実装 — デスクトップ実装の専用 JDBC 接続に相当。下記「DatabaseMerger」参照）,
    AndroidSqliteSupport.kt（`NoOpDatabaseErrorHandler` — バンドル SQLite の既定ハンドラは破損と
    判定した DB ファイルを削除する。AAR の逆アセンブルで確認済み。加えて両者が共有する
    `setBusyTimeout()`/`userVersion()`）, FilePicker（Storage Access Framework の
    `OpenDocument`/`CreateDocument`。この `expect object` は自身では `ActivityResultLauncher` を
    持てないため AndroidFilePickerHost 経由）, KeystoreTokenStorage（クラウドプロバイダーごとに
    Android Keystore 保持の AES-256/GCM 鍵。sync-architecture.ja.md の「トークン保存先」参照）,
    AndroidOAuthCallback.kt（`dispatchOAuthCallbackIfPresent`。`keryx://` OAuth リダイレクト用に
    `:androidApp` の `MainActivity` から呼ばれる — デスクトップの `main.kt` の URI ルーティングに相当）,
    AndroidOpmlOpen.kt（`handleOpmlOpenIfPresent`。`.opml` の「Keryx で開く」`ACTION_VIEW` インテント用に
    同じ `MainActivity` から呼ばれる — デスクトップの `.opml` ファイル関連付けに相当。
    `platform/FilePicker.android.kt` の `readTextFromUri` で `content://` `Uri` を読み取り、
    commonMain の `presentation/settings/OpmlOpenHandler.kt` の `requestOpenedOpmlImport` に委譲する。
    読めないファイルは `null` として渡し、設定 ▸ データに失敗を表示させる）,
    nativeContextMenu（適応レイアウトのフェーズで実装した実際の
    長押し DropdownMenu — タップと長押しの判別は KDoc 参照）, BackHandler（`androidx.activity.compose.BackHandler`
    へ委譲。対になる `PredictiveBackHandler` は `androidx.activity.compose.PredictiveBackHandler` へ委譲し、
    各 `BackEventCompat` を `BackProgress` に変換する）, PlatformOs（isTouchPrimary = true, hasNativeAppMenu = false, hasSystemTray = false — Android にはメニューバーやシステムトレイが
    無いため、`FeedListPane` 自身の設定用フッター行（スクロールするフォルダー/タグ/フィード一覧の下）が
    Android の設定への導線となり、`GeneralTab` がバージョン情報を持つ）,
    SelfUpdateCheck（インストール元パッケージ名に基づく判定、[background-update.ja.md](background-update.ja.md) 参照）,
    NotificationPermission（`POST_NOTIFICATIONS` 用に `rememberLauncherForActivityResult` をラップし、再開時に許可状態を読み直し、`Settings.ACTION_APP_NOTIFICATION_SETTINGS` を開く。その周りの流れは `ui/settings/NotificationPermissionFlow.kt`）+
    AndroidStartupTasks.kt（`runAndroidStartupTasks`。`:androidApp` の `MainActivity` から呼ばれる）+
    background/（`FeedRefreshWorker` + `BackgroundRefresh.kt` の `startBackgroundRefresh`。
    `WorkManager` ベース — Android のバックグラウンド/通知の全体像は
    [background-update.ja.md](background-update.ja.md) を参照）, platform/update/AndroidUpdateInstaller
    （`PackageInstaller` セッション＋その結果を受ける動的登録の `BroadcastReceiver` — 下記
    「アプリ内アップデート」参照）
  androidMain/res/  `works.merc.keryx.app.R` を生成する通常の AGP リソースディレクトリ
    （`values/`、`drawable/` など）— 上記 `commonMain/composeResources/`（Compose Multiplatform
    自身の仕組みで、リソース ID ではなく型付きの `Res.drawable.*` アクセサーを生成する）とは別物。
    `:composeApp` は `:androidApp` 自身の `res/` に依存できないため、生の `@DrawableRes Int` が
    必要な Android リソース（例: `NotificationCompat.Builder.setSmallIcon`）はここに置く必要がある
    — 現状は `drawable/ic_stat_keryx.xml`（`AndroidNotificationSink.kt` が投稿するステータスバー/
    通知ドットのアイコン。background-update.ja.md 参照）のみ
  commonTest/ + desktopTest/ + androidDeviceTest/（実機/エミュレータが必要な Android 実装向け計装テスト
    — DatabaseMerger のバンドル SQLite ネイティブライブラリだけでなく、Android Keystore
    （`KeystoreTokenStorageDeviceTest`）、同意画面のホスト（`AndroidAuthorizationHostDeviceTest`）、
    Storage Access Framework（`FilePickerDeviceTest`）も含む。
    testing.ja.md 参照）
```

パッケージルートは `works.merc.keryx.app`（`keryx.merc.works` の逆順 DNS）。

ルート直下の別モジュール `androidApp`（`com.android.application`。上記の Kotlin Multiplatform
ソースセット構成には含まれない）は `AndroidManifest.xml`、`KeryxApplication`（プロセス全体の初期化:
`AndroidAppContext.init`、`startKoin`、`configureImageLoader`、FTS バックフィルの
`ensureIndexedIfTableAbsent()`（プロセス起動のたびに呼ばれる軽量版——db-schema.ja.md の `articles_fts` 節参照）、
`startBackgroundRefresh`）、`MainActivity`（`setContent { App() }`、続けて
`runAndroidStartupTasks`）に加え、自身の `res/`（ランチャーアイコン、`values/strings.xml`、
`backup_rules.xml`、`data_extraction_rules.xml`）、サイドロード可能な GitHub ビルドと Play ストア版を
分ける `github` フレーバー用の `AndroidManifest.xml`（加えて、アプリ内アップデート確認をオプトアウトする
`fdroid` フレーバー用のもの —— 下記参照）、Google Drive のバックエンドを供給するフレーバーごとの
`FlavorIntegration.kt`（`github`/`play` は `src/gms/`、`fdroid` は `src/fdroid/`）、そして `androidTest/`（
`KeryxSearchBarAndroidTest`、`NativeMenuAndroidGestureTest`、`KeryxSettingRowAndroidGestureTest` ——
上記の `androidDeviceTest` とは異なり、実機/エミュレータが必要な計装 Compose UI テスト）を持つ。
これが別モジュールになっているのは、AGP 9 の
`com.android.application` プラグインが Kotlin Multiplatform プラグインと同一モジュールで併用できない
ため — `composeApp` は代わりに `com.android.kotlin.multiplatform.library` による Android ライブラリで、
`androidApp` がそれに依存してインストール可能な APK を生成する。

**`:androidGms` と 3 つの配布フレーバー。** `androidApp` には 3 つの product flavor（`github`・`play`・
`fdroid` —— build.ja.md の「Android（APK / AAB）」参照）がある。`:shared` と `:composeApp` は KMP
ライブラリなので flavor を持てず、その `androidMain` に Google Play 開発者サービスの依存を置くと
全 flavor に届いてしまうが、F-Droid の掲載ポリシーはそれを禁止している。そのため Play 開発者サービスを
必要とするものはすべて `:androidGms`（`:composeApp` に依存する Android ライブラリ）に置き、これに依存
するのは `github` と `play` flavor だけにしてある。両者は `:shared` の 1 つのインターフェース
`AndroidGoogleDriveBackend`（`isAvailable(context)` と `provider(client, tokenStorage)`）とその保持
オブジェクト `AndroidGoogleDriveSupport` で接する: 各 flavor の `FlavorIntegration.kt` が
`googleDriveBackend` を公開し（`github`/`play` は `PlayServicesGoogleDriveBackend`、`fdroid` は
`null`）、`KeryxApplication.onCreate` が `AndroidAppContext.init` の直後、Koin の起動前にそれを登録
する。`CloudStorageAvailability.googleDriveAvailable` と `platformModule` の `extraProviders` はどちらも
登録済みのバックエンドを参照するので、何も登録されていなければ Google Drive は利用不可・未登録になる ——
Play 開発者サービスの無い端末とまったく同じ状態で、UI はその違いを区別する必要がない。

## レイヤーの責務

| 層 | 責務 | 主な技術 |
| --- | --- | --- |
| UI | 画面描画・入力受け取り | Compose |
| ViewModel | UI 状態保持・イベントを Repository に委譲 | androidx.lifecycle + Koin |
| Repository | ビジネスロジック・同期・競合解決 | Kotlin クラス |
| DataSource | DB / HTTP / ファイル IO | SQLDelight / Ktor / dart:io 相当（java.io） |

### 1 つの操作には 1 つの実装

複数の経路（ツールバーのボタン・メニューバー・コンテキストメニュー・キーボードショートカット・ジェスチャー・
アクセシビリティ操作・トレイ）や複数の UI（Compose・SwiftUI）から実行できる操作は、効果・有効/無効の条件・
フィードバックを、全経路が呼ぶ共通のコード 1 か所から得る。経路は入力（どの項目に対してか）を集めてそれを呼ぶ
だけで、効果・有効条件・フィードバックを自前で再実装しない。これにより、`external-spec.ja.md` §9（「複数の経路から
実行できる操作」）が求めるとおり、どの経路も同じように振る舞う。

役割は 2 つに分かれる。

- **判断と有効条件の述語**は、両 UI が必要とする限り `:shared` の `presentation/`（純粋関数または ViewModel の
  メソッド）に置く。Compose と SwiftUI はそれぞれ判断を導き直すのではなく、同じコードを呼ぶ。これは state holder が
  すでに共有コードにあることからの帰結である（「Apple ネイティブアプリ（SwiftUI）」の「共有 Kotlin コード」を参照）。
- **プラットフォーム側の実行**（クリップボードへの書き込み、スナックバーの表示、ウィンドウ操作）は UI ごとに持ち、
  それも UI ごとに 1 つのハンドラにまとめる。経路ごとには持たない。

現在のコードにある実例:

| 操作 | 唯一の実装 | それを呼ぶ経路 |
| --- | --- | --- |
| 今すぐ同期 | `presentation/ManualSync.kt`（`canSyncNow` / `syncNow`。加えて、操作を出すかどうかの `connected` と、ツールチップが示す無効の理由 `disabledByAuth`）。実装は `CloudSyncController` | Home のツールバーのボタンとフィードメニュー（`HomeViewModel` 経由）、SwiftUI の `Commands`、設定 ▸ クラウド同期 |
| クラウドのプロバイダーを選ぶ（すぐ接続するか、切り替えを確認するか） | `CloudSyncController.connectionReplacedBy`（接続が解除されるプロバイダー。確認に名前を出す。null なら通常の `connect`） | 設定 ▸ クラウド同期。Compose（`CloudSyncTab.kt`）と SwiftUI（`CloudSyncSettingsTab.swift`）の両方 |
| 接続中のプロバイダーから離れる（接続解除、または別のものへの切り替え）前の確認 | `CloudSyncController.askToLeave` → `leaveConfirmation`（`LeaveConfirmation`。どこから離れてどこへ移るか、本文がこの端末にない記事の件数、案内）、`downloadMissingTexts`、`closeLeaveConfirmation`。同意すると `confirmLeaving` を呼ぶ（自分で運用するサーバーのプロバイダーでは、サーバーの入力後に `switchAsAgreed`）。離れるのも取得するのも確認の対象だった接続だけで、接続が変わっていればもう一度確認する | 設定 ▸ クラウド同期。Compose（`LeaveConfirmationText`）と SwiftUI（`leaveConfirmationMessage`）の両方 |
| Nextcloud への接続（サーバーのアドレス） | `presentation/settings/NextcloudServerController.kt`（正規化と `status.php` の確認 → `CloudConnectRequest`）。続けてその request で `SetupController.connect` / `CloudSyncController.connect` / `switchAsAgreed` / `reconnect` | セットアップと設定 ▸ クラウド同期（接続、確認後の切り替え、`reconnectServerUrl` を初期値にした再接続）。Compose（`NextcloudServerDialog`）と SwiftUI（`NextcloudServerSheet`）の両方 |
| 設定を開く | `ui/navigation/SettingsOpenRequests.kt`（`request` / `requestIfReachable`。Home が表示されるまで保留し、解放するのは `App.kt` だけ。タブが `null` なら既定の入口 — Android はカテゴリ一覧、デスクトップは先頭タブ — で、通知・アップデート項目・OPML はタブを指定する） | アプリケーションメニューの「設定…」/ ⌘,（と Android のフィード一覧の設定行）、通知の `ShowSettingsTab` 行、トレイ / Help メニューの更新項目、OPML のインポート/エクスポート |
| メニュー項目の有効/無効 | `presentation/menu/MenuState.kt` の `computeMenuUiState` → `MenuUiState` のフラグ | デスクトップのメニューバー（`AppMenuBar.kt`）と SwiftUI の `Commands`（`HomeCommands.swift`、`KeryxSdk.menuState` 経由） |
| 既読 / スターの設定 | `HomeViewModel.setRead` / `setStarred`（指定した状態の書き込みと、その楽観的なピン留め） | 特定の状態を設定するすべての経路（例: 記事行のコンテキストメニュー） |
| OPML のインポートを終える | `presentation/settings/OpmlTransferController.kt` の `importBegun`（`tryBegin` で確保済みのインポートを実行し、必ず `finish` する。キャンセル時は結果なし） | `OpmlTransferController.importDocument`、Compose の `SettingsViewModel.importOpml`（ファイル選択の後）、SwiftUI の `OpmlTransferObservable`（パネルの `importOpml(from:)` と、開かれたファイルの `importDocument(_:)`。コントローラが断った要求は捨てずに戻す） |
| 待っている OPML の要求で設定 ▸ データを開く | `presentation/settings/OpmlTransferController.kt` の `shouldPresentOpmlRequest`（要求が待っていて、何も実行中でない） | Compose の `App.kt` と SwiftUI の `OpmlRequestPresenter`（`OpmlTransferObservable.shouldPresentRequest` 経由） |
| 記事行メニューの既読ラベル | `presentation/home/ArticleListModel.kt` の `articleReadAfterContextMenuOpen`（メニューを開いた時点で既読か: もともと既読か、開いたときに行が選択された） | Compose の `articleRowMenuEntries` と SwiftUI の `ArticleRowMenuState.items`（直接呼ぶ）。各 UI は、自分の開き方で行が選択されたかどうかだけを求める（macOS の SwiftUI は `ArticleRowMenuState.opensBySelecting` で、`.selectsOnContextMenu` が選択に使うのと同じポインタのホバーから求める。iOS の長押しは行を選択しない） |
| 記事行メニュー（SwiftUI） | `Bridge/ArticleRowModel.swift` の `ArticleRowMenuState.items`（項目、順序、ラベル、有効・無効、区切り）と `Home/ArticleRowMenu.swift` の `ArticleRowMenu.perform`（項目の動作） | macOS の `ArticleRowView` の `.contextMenu` と、記事一覧のコレクションビュー（`ArticleCollectionView`）が出す、iOS の `ArticleRowMenu.configuration` の `UIMenu` |
| 記事 URL のコピー（判定） | `presentation/home/ArticleListModel.kt` の `articleUrlCopyPlan` → `ArticleUrlCopyPlan`（クリップボードに書き込むか、リーダーの ✓ を光らせるか、アプリ内で確認を出すか。最後のものは共有の `platformShowsOwnCopyConfirmation` と、そのプラットフォームで ✓ が確認になるかどうかから決まる: OS が確認を出すなら出さない、デスクトップでは ✓ が光らないときだけ、タッチ端末では毎回） | Compose の `ArticleUrlCopier.copy` と SwiftUI の `ArticleUrlCopy.perform`（`HomeObservable.copyArticleUrl`）。どちらもその結果を実行するだけ |
| 記事 URL のコピー（Compose） | `ui/home/ArticleUrlCopier.kt` の `ArticleUrlCopier.copy`（クリップボード、リーダーの ✓ の pulse、Android のスナックバー） | リーダーのコピーボタン、⌘/Ctrl+Shift+C、メニューバー、記事行のコンテキストメニュー |
| 記事の共有（Compose、Android） | `ui/home/ArticleSharer.kt` の `ArticleSharer`（`canShare` / `share`。どちらも `:shared` の `canShareArticleUrl` に従い、後者は `platform/ShareSheet` の expect を呼ぶ。Android は `ACTION_SEND` を `Intent.createChooser` で包む）。`platformSupportsShare` が `false` のプラットフォーム（デスクトップ）では `rememberArticleSharer` が `null` を返し、どの経路も表示しない | リーダーの共有ボタン、記事行の長押しメニュー |
| 記事行のスワイプ | `presentation/home/ArticleSwipeActions.kt` の `articleSwipeLeadingAction` / `articleSwipeTrailingAction`（各辺に出す操作）と `HomeViewModel.performSwipeAction`（`setRead` / `setStarred` で実行する） | iOS の `.swipeActions` と macOS のテーブルの行アクション（どちらも `ArticleSwipeActionStyle` 経由）、Android の `articleRowSwipe` と TalkBack のカスタムアクション |
| アプリ外からのフィード追加の入力済み表示 | `:shared` の `presentation/home/AddFeedRequests.kt`（`requestFromSharedText` / `requestFromFeedLink`。Home が表示されるまで保留する。要求ごとに専用の id を持つので、同じ URL をもう一度要求してもダイアログを開き直す。Home だけが取り出す——Compose の `HomeScreen` の `AddFeedRequestOpener` と SwiftUI の `AddFeedRequestPresenter`。後者はほかのシート、ポップオーバー、アラートの表示中も待つ）、`presentation/home/SharedFeedUrl.kt`（`extractSharedFeedUrl` が共有テキストから、`feedSchemeUrl` が `feed:`/`feeds:` リンクから URL を取り出す）と `presentation/home/IncomingLink.kt`（`isFeedLinkScheme` と、Android の `MainActivity` に、インテントが共有か、`feed:` リンクか、履歴からの再起動か、OPML ファイルのようなそれ以外かを伝える `incomingLinkRoute`） | 他の Android アプリから Keryx へ共有されたリンクと、Android で開いた `feed:` リンク（`AndroidSharedLink.kt`）。Apple では、`KeryxShare` 拡張が渡したリンク（`SharedLinkInbox` に置かれ、`AppModel.takeSharedLinks` が `KeryxSdk.requestAddFeedFromSharedText` で渡す。拡張で確定した購読は代わりに `App/SharedSubscriptionApplier.swift` と `KeryxSdk.subscribeSharedFeeds` を通り、失敗したときはリンクとしてこの経路に戻る）と、`onOpenURL` に届いた `feed:` リンク（`KeryxSdk.requestAddFeedFromFeedUrl`） |

**既存の操作に経路を足す**ときは、既存のハンドラ/述語を呼ぶ。共通のものがまだない（操作の処理が 1 つの経路の中に
ある）場合は、先にそれを切り出して他の経路をそこへ移し、それから新しい経路を足す。

## 主要クラス

### DatabaseDriverFactory（expect / actual）

`commonMain` に `expect class DatabaseDriverFactory { fun create(): SqlDriver }`。desktop の `actual` は
`ImmediateTransactionSqliteDriver`（SQLDelight の `JdbcSqliteDriver` を包んだもの）を生成し、`PRAGMA user_version` を見て
`KeryxDatabase.Schema` の create / migrate を自前で駆動する（SQLDelight の JVM ドライバはスキーマバージョンを自動追跡しないため）。

このドライバは、ステートメントの間もコネクションを開いたまま保持する（`SqliteConnectionPool`）。`JdbcSqliteDriver` だけでは
ステートメントごとに開き、そのたびに SQLite がスキーマ全体を読む。使っている間、コネクションはそのスレッドだけのものになる。同時に使える
本数に制限はなく、使われていないものは最大 `MAX_IDLE_CONNECTIONS`（4）本を開いたままにする。これらはロックを持たない。何かが失敗した
コネクションは保持せずに閉じる：`SQLITE_BUSY` で拒否された `COMMIT` は、トランザクションを、したがって書き込みロックを、コネクションに残すため。
ステートメントがどのコネクションで動くかは決まっておらず、ステートメントが設定したことはそのコネクションに残る。そのため `ATTACH`、コネクションを
設定する `PRAGMA`（`user_version` はファイルのもの）、生の `BEGIN` はドライバ越しに実行しない。一時テーブルは、
作って消すまでを 1 つのトランザクションで行う場合だけ使える。データベースのファイルは、アプリの実行中ずっと開いている。

`user_version` が `KeryxDatabase.Schema.version` より**新しい**場合は、より新しいビルドがファイルをマイグレーション
したことを意味する（新しいリリースの上に古いリリースを入れ直した場合や、より新しい開発ビルドを同じデータディレクトリで
動かした場合。サンドボックス化された SwiftUI アプリがこれを共有することはない——下記「Apple ネイティブアプリ（SwiftUI）」参照）。desktop の `actual` は
何も書き込む前にこれを拒否する：`requireSupportedSchemaVersion`（`data/local/DatabaseSchemaGuard.kt`）が
`DatabaseTooNewException` を投げる。`main.kt` は Koin の起動直後にドライバを先に開くので、この失敗は 1 回だけ、
ローカライズされたメッセージボックス（`DatabaseTooNewDialog.kt`）として表示され、その後アプリは終了する。Android では
open helper の `onDowngrade` が同じ例外を投げ、起動画面がそれを知らせる（下記「起動：UI スレッドではデータベースを読まない」）。

Android の `actual` は `AndroidSqliteDriver` を生成する。こちらは `onCreate`/`onUpgrade` コールバックで
`Schema.create`/`migrate` を自動的に駆動するため、desktop のような `PRAGMA user_version` の手動管理は
不要。端末標準の SQLite ではなく `com.github.requery:sqlite-android` のバンドル SQLite
（`RequerySQLiteOpenHelperFactory`、`androidx.sqlite.db.SupportSQLiteOpenHelper.Factory` の実装）を
使う — AOSP の SQLite ビルドは FTS5 自体を含んでいないため、`articles_fts` の `tokenize='trigram'` は
どの API レベルでも端末標準の SQLite では動作しない。詳細な理由と撤退条件は
`.claude/rules/android-sqlite-bundling.md` を参照。`busy_timeout`/`foreign_keys` は
`AndroidSqliteDriver.Callback.onConfigure` から設定する。なお `PRAGMA busy_timeout=N` は結果行として
新しい値を返すため、`execSQL` ではなく `SupportSQLiteDatabase.query` を経由する必要がある点に注意
（requery は結果行を返す文を `execSQL` に渡すと拒否する）。

### FtsManager / FtsSearch

`articles_fts`（FTS5 trigram, `content='articles'`）を生 SQL で管理する。SQLDelight のスキーマには含めない。
`FtsSearch.search()` は語の長さで
分岐する — 3 文字以上の語は `articles_fts MATCH`（ランク順）を実行するが、trigram トークナイザはそれより
短い語を索引化できないため、2 文字の語は `LIKE` フィルタとして扱う（長い語が1つでもあればマッチ済みの行への
追加 AND、全語が2文字ならマッチ ID なしの単独 `LIKE` 走査を `published_at DESC` 順・
`SEARCH_FALLBACK_RESULT_LIMIT` 上限で行う。FTS ランクが存在しないため）。両経路のハイライトマーカーは
FTS5 の `highlight()` ではなく Kotlin 側（`markTerms`）で生成し、`LIKE` で拾った短い語も FTS 一致と
同じ見え方でマークされる。正確な文字数の閾値は [db-schema.ja.md](db-schema.ja.md) の `articles_fts` 節を参照。
- **ライブ DB の `articles_fts` は決して DROP しない** — 索引は端末から出ない：転送ファイルは同期対象の
  テーブルだけから作る（`DeltaExporter`）ので、
  どこでも DROP する必要がなく、実行中の検索が `no such table` に当たることはない。
- **Hot path**（フィード更新・同期マージ後）は `FtsManager.indexMissing()` で新規行のみを増分投入する
  — 全体を索引し直す `'rebuild'` は `O(索引済みテキスト全体)` で重く、実行中の検索をブロック/0件化
  しうるため決して使わない。
- **Heal。** インデックス全体の再構築は稀な heal パスでのみ行う: 日次アイドルパス
  （`domain/StartupMaintenanceTasks.kt` の `maybeRebuildFtsIndex`。`lastFtsRebuiltAt` + `ActivityCenter`
  のアイドル状態がゲート。desktop の `StartupTasks.kt` と Android の起動処理の両方から呼ばれる）が、
  増分投入では古いままの内容を再索引する。
- **起動時。** desktop はウィンドウを開く前にテーブルを作り（`FtsManager.createTable()`）、未索引行を
  バックグラウンドでバックフィルする。Android は軽量版 `ensureIndexedIfTableAbsent()` をプロセス起動のたびに呼ぶ
  （理由は db-schema.ja.md の `articles_fts` 節参照）。Apple の SDK は `KeryxSdk.start` でテーブルを作り、
  欠けている行は `prepareSearchIndex()` が補完するので、テーブルの有無はシーンが active になるかどうかに
  左右されない。
- **並行性。** `DatabaseDriverFactory` で設定する `busy_timeout` により、検索は増分投入や rebuild の
  短い書き込みロックをエラーにせず待ち抜ける。

### NetworkConditionMonitor（expect / actual）

`platform/NetworkConditionMonitor.kt` はインターフェイス — `condition: Flow<NetworkCondition>`
（`core/NetworkCondition(metered, dataSaver)`。最初に現在値、以後は変化のたびに流す）と
`supported: Boolean` — と、`sharedModule` がシングルトンとして登録する
`expect fun platformNetworkConditionMonitor()` を宣言する。`expect class` ではなくインターフェイスにして
いるのは、テストで `:testing` の `FakeNetworkConditionMonitor` に差し替えられるようにするため。actual:

- **Android**（`androidMain`）: `AndroidAppContext` 経由の `ConnectivityManager`。初期値は `activeNetwork`
  の capabilities から同期的に読むので、`WorkManager` で起こされた直後でも仮の値で判断しない。以後の変化は
  `registerDefaultNetworkCallback` と、実行時に登録する `ACTION_RESTRICT_BACKGROUND_CHANGED` レシーバーで
  追う。`ACCESS_NETWORK_STATE` が必要。
- **iOS**（`iosMain`）: `nw_path_monitor`（`isExpensive` / `isConstrained`）。最初のパス通知までは何も流さない。
- **デスクトップ / macOS**（`desktopMain`、`macosMain`）: `UnrestrictedNetworkConditionMonitor` — 常に
  制限なしで、`supported = false`。

利用者は `domain/NetworkUsagePolicy` で、`SharedModule` で `SyncRepository` と `RefreshCycleRunner` に
配線される（`CloudSyncController.meteredSettingSupported` は `supported` を読む）。
[sync-architecture.ja.md](sync-architecture.ja.md) の「ネットワークゲート」参照。

Android と iOS では、設定画面のクラウド同期タブの「モバイルデータ通信での自動同期」— 3 択（「同期しない」・
「差分のみ同期」・「常に同期」。Compose では `SegmentedControl`、SwiftUI では `Picker`。選択で画面の高さが変わらない
よう、2 つの説明は常に表示し、各選択肢は `SegmentedControl` の `label` で見出しとあわせて読み上げる）— は、プロバイダに接続しているかどうかにかかわらず表示する（端末ごとの設定なので、接続前にも選べる）。`SyncRepository.syncDeferredForNetwork` が立っている間は、接続中プロバイダーの行に、
データ通信量を抑えるため同期を保留中で、制限のない回線に接続すると同期する旨を表示する。どの制限によるものかは
区別しない（従量制ネットワークの場合も、「差分のみ同期」で止めた大きな転送の場合も、どの設定でも解除されない
データセーバー / 低データモードの場合もある）。

### DatabaseMerger（expect / actual）— 同期マージの要

ATTACH DATABASE マージは**専用の JDBC コネクション 1 本**で行う。デスクトップの
ドライバは、保持している複数のコネクションのどれかでステートメントを実行するため、`ATTACH` が後続のマージ文に
見えないことがある。`DatabaseMerger` が attach → バージョン確認 → マージ（トランザクション）→ detach を
1 コネクションで完結させる。

入口は 2 つで、各 `actual` の実装は 1 つ: 差分同期の転送ファイル用の `mergeTransport`（`TransportSchema` と照らす
——そのバージョン、`TransportFiles.prepareForMerge` によるマイグレーション、分類のスキーマ確認には
`TransportFiles.schemaMatches`。`KeryxDatabase.Schema.migrate` は決して実行しない）と、差分同期以前のデータベース用の
`merge`（`KeryxDatabase.Schema.migrate` でマイグレーションし、`MergeSchema` と照らす）。

プラットフォーム固有なのは SQLite ドライバとのやりとりだけである。判定*ロジック*自体は `commonMain` に
ある: `domain/MergeFailureClassifier`（純粋関数。失敗カテゴリと、カテゴリごとに必要な判断材料 →
`CloudDataIncompatibleException?`。入力と、それを集めるために各 `actual` が実行するチェックは
[sync-architecture.ja.md](sync-architecture.ja.md) の「マージ失敗の分類」を参照）と `domain/MergeSchema`（スキーマバージョンごとの期待
テーブル/カラム。純粋なデータ）。デスクトップの `actual` が担うのは、原因チェーンを辿って
`org.sqlite.SQLiteException` を見つけ、`resultCode.code and 0xFF` を `SqliteFailureCategory` へ変換し、
判定結果をログに出し、`validateSchema` で `MergeSchema.EXPECTED_SCHEMAS` に対して `PRAGMA table_info` を
実行することだけ。Android の `actual` は別経路で同じカテゴリを供給する — その
`android.database.sqlite.SQLiteException` は（デスクトップが読む JDBC ドライバの数値コードと違い）
数値コードを公開しないため、投げられた例外自身のサブクラスで分岐する
（`SQLiteConstraintException` → `CONSTRAINT`、`SQLiteDatabaseCorruptException` → `CORRUPT`、
いくつかの named サブクラス → `OTHER`、素の `SQLiteException` → `STATEMENT_ERROR`。ここは
`validateSchema` が解消すべき曖昧さそのものと一致する） — それ以外は同じ attach → バージョン確認 →
マージ → detach の手順を、専用の `io.requery.android.database.sqlite.SQLiteDatabase` 接続上で、
ライブラリの既定ではなく `NoOpDatabaseErrorHandler` を指定して開いて実行する（既定ハンドラは破損と
判定した DB ファイルを削除する — バンドル AAR の逆アセンブルで確認済み。`platform/AndroidSqliteSupport.kt`
参照）。

この端末が送る差分を作る `DeltaExporter`（と、ベースのセグメントとディレクトリを作る `BaseExporter`）にも同じ
「ロジックは commonMain、コネクションは actual」という分割が当てはまる: `domain/DeltaExportSql`（`MergeSql` と同様、純粋なデータ）が、差分と最初のベースのスナップショットが実行する
すべての文を持つので、どのプラットフォームも同じ文を同じ順序で実行する。
異なるのはコネクションだけで、`TransportConnections` の `expect` が供給する（JDBC、requery のバンドル SQLite、
`RawSqliteConnection`）。requery が書き込み可能なコネクションで作る Android の `android_metadata` テーブルは、
プラットフォームごとに特別扱いせず、`DeltaExportSql.platformCleanupStatements` がすべての転送ファイルから DROP する。

### CloudSession / SyncRepository

`CloudSession` が現在の `CloudStorage`（デスクトップは Dropbox / OneDrive / Google Drive / Nextcloud、Android と Apple も
同じ 4 つだが、Google Drive は Android では Play 開発者サービスのある端末のみ、Apple ではクライアント ID を設定したビルドのみ）を提供し、アクセストークンの自動
リフレッシュを担う。ただし Android の Google Drive だけは例外で、トークンを所有するのは本アプリでは
なく Play 開発者サービスであるため、プロバイダ自身がライフサイクル
`CloudSession.CredentialLifecycle.PlatformOwned` で供給し、リフレッシュは一切行わない — sync-architecture.ja.md の「Android での Google Drive」参照。
各プロバイダーの `CloudSession.CredentialLifecycle` は次の 3 つのいずれか。`OAuth` は期限切れのアクセストークンを
保存済みのリフレッシュトークンで更新し、切断時にアクセストークンを失効させる。`PlatformOwned` はリクエストのたびに
プラットフォームから新しいアクセストークンをもらい、何もリフレッシュせず、切断時は保存済みの認証情報を使わずにプラットフォーム側の許可の取り消しを求める（ベストエフォート。失敗する場合や、取り消すトークンがない場合がある）。`Static`（Nextcloud）は期限のない認証情報
（アプリパスワード）を保存したまま渡し、切断時にプロバイダー自身の失効処理を呼ぶ。`CloudSession.serverUrlOf` はアプリパスワード
方式のプロバイダーの接続先サーバーを読み、Nextcloud の再接続はそれを初期値として示す。
sync-architecture.ja.md の「認証情報のライフサイクル」参照。
`SyncRepository` はスケジュール、ゲート、ユーザーに見せる状態とデバウンス（`SyncScheduler`）を受け持ち、
フロー自体は `DeltaSync` で実行する：ポインタの読み取り → 一覧 → 受信（各差分とベースを `DatabaseMerger` で
マージし、保留中の `search_text` を再計算してから新記事を `indexMissing` で索引）→ 送信（`DeltaExporter` が
outbox を差分に、`BodyUploader` が大きな本文を本文ファイルに書き出す）→ 足りない記事の本文の取得（`BodyFetcher`）→ 畳み込みとガベージコレクション
——sync-architecture.ja.md の「同期フロー」参照。転送ファイルは同期対象のテーブルだけを運ぶので、ライブ DB の
FTS は触らない。
`SyncRepository` の `localDbPath` の既定値は `platform/DatabaseFile.kt` の `databaseFilePath()`
— プラットフォームごとにライブ DB の実パスを解決する唯一の `expect` 関数（db-schema.ja.md 参照）。

### アプリ内アップデート

`domain/UpdateRepository` は上記の `SyncRepository` と同じ種類の、アプリのライフタイムを持つ
Koin `single` のオーケストレーターであり、`StateFlow<UpdateState>` をアップデートの状態を表示する
UI 側の各面（Updates タブ、トレイ）が読む——設定ダイアログを閉じても進行中のダウンロードはキャンセルされない。
通知センターはこの状態を読まない。`UpdateRepository` が選んだ通知だけを `NotificationCenter` に投稿する
（`background-update.ja.md` の「アプリ内アップデート」参照）。これは
3 つのシームを組み合わせる: `domain/UpdateChecker`（候補選択とバージョン比較のポリシーのみ——
GitHub Releases への HTTP リクエストと JSON パースは `data/remote/ReleaseFeedSource` に住み、
`UpdateChecker` は自分のコンストラクタと同じ引数から内部でそれを組み立てる。依存として
受け取らないのは、多数のテストが直接使っているこのクラス自身のコンストラクタ形状を、
単なる内部の層分けの都合で変えたくないため）、
`data/remote/UpdateDownloader`（手動リダイレクト追従＋ホスト allowlist＋digest 検証。
`FeedFetcher` 自身が自前のリダイレクト処理に使っている「共有クライアントのプラグインに頼らず
手で書く」という形をそのまま踏襲）、そして `domain/UpdateInstaller`（新規の expect 相当の
interface——その実装自体は隣接する場所ではなく `platform/update/` にある。`OsNotificationSink`
とまったく同じように `platformModule` 経由でバインドされるプラットフォームごとの
`single<UpdateInstaller>` で、テストではフェイクに差し替えられる）。
何をすべきかを決める 2 つの純粋な `domain/` 関数はネットワークにもファイルシステムにも触れない
ため、どちらも素の `commonTest` の対象になる: `UpdateAsset.kt` の `selectUpdateAsset`
（`platform/InstallLocation.kt` の `detectInstallLocation()` を踏まえて、どのリリースアセットか）
と `UpdateInstallPolicy.kt` の `updatePlan`（そのアセットで何をすべきか——自己置換、OS の
インストーラーへの引き渡し、リリースページへのフォールバックのいずれか）。`UpdateInstaller.canInstall(plan)`
は意図的に純粋関数では**ない**——プラットフォームの `actual` が「今はダメ」と言える唯一の場所で
あり、その理由は `updatePlan` 自身には知りようがないもの（典型的には Android の実行時インストール
同意状態）だからである。それでも `UpdateInstallPolicy.kt` の `canInstallAndroidApkUpdate` は
その*判断*自体を 1 つの boolean を受け取る純粋関数として切り出しており、`androidMain` 自体には
JVM でテスト可能なユニットテストのソースセットが無いにもかかわらず `commonTest` でカバーされて
いる（testing.ja.md 参照）。`platform/ScrollIndicatorGeometry.kt` の純粋関数群も同じ理由で同じ形を
採っている——Android のスクロールインジケーターの thumb 比率計算は純粋なので commonMain に置かれ
commonTest でカバーされる。デスクトップ側からは一度も呼ばれないにもかかわらず、である。

上記の `selectUpdateAsset` と `updatePlan` に並ぶもう 1 つの純粋関数が、意図的に `domain/` の
外に置かれている: `ui/settings/ReleaseNotesText.kt` の `plainTextReleaseNotes`（Updates タブの読み取り専用サマリー
向けの Markdown → プレーンテキスト変換）は更新ポリシーではなく UI 層の表示整形であり、
`:shared` の `presentation/Formatting.kt`（`formatTimestamp`）や `ui/i18n/ErrorMessages.kt` が `domain/` の外に
置かれているのと同じ理由による。唯一の呼び出し元も `ui/settings/UpdatesTab.kt` である。

デスクトップと Android の `UpdateInstaller` actual はコードを一切共有していない——デスクトップ
（`platform/update/DesktopUpdateInstaller.kt`）は `platform/update/ArchiveExtractor.kt` 経由で ZIP を
展開し（macOS は `ditto`——署名済みバンドルが自身の symlink を封印しているため。それ以外は
`platform/ZipExtractor.kt`（`jvmCommonMain`。`Gzip` とまったく同じ形で Android と共有）。
[background-update.ja.md](background-update.ja.md) 参照）、現在のインストール先の
隣にステージングしてから、`platform/update/UpdateScriptWriter.kt`（純粋な文字列テンプレート——
本文そのものを直接アサーションで検証し、実際に起動することは無い）が生成した detached ヘルパー
スクリプトへ、`platform/update/DetachedProcess.kt` の `ProcessLauncher` シーム
（`data/cloud/SecurityCliTokenStorage.kt` の `CommandRunner`/`RealCommandRunner` の分割を踏襲）
経由で引き渡す。`main.kt` がアプリ全体を終了するのは、この引き渡しが `Launched` を返した
ことを受けて流れる `UpdateRepository.installLaunched` シグナルによってのみで、まだ展開中に
立つ `UpdateState.Installing` を理由に終了することはない。Android
（`platform/update/AndroidUpdateInstaller.kt`）は代わりに、ダウンロードした APK を
`PackageInstaller` セッションへストリーム書き込みする。挙動面の全体（状態機械、プラットフォームごとの
インストール手順、提示のしかた）は `background-update.ja.md` の「アプリ内アップデート」を、
完全性検証の信頼モデルについては `SECURITY.ja.md` を参照。

### Provider / DI（Koin）

`appModule`（commonMain）にリポジトリ・サービス・ViewModel を登録——desktop と Android 共通。
`platformModule` は各プラットフォームが個別に持つ: desktop 版は HttpClient・TokenStorage・CloudSession・
CloudConnectFlow・`OsNotificationSink`・`UpdateInstaller` を登録し、Android 版は Android 固有の実装
（OkHttp ベースの HttpClient、`KeystoreTokenStorage`、Dropbox・OneDrive・Nextcloud に加え、Play 開発者サービスが
利用できる環境でのみ Google Drive も持つ `CloudSession` 等——上記「Android」各節参照）を登録する。
各プラットフォームの `platformModule` は、Nextcloud 用に自分の `LoginPageLauncher` を `cloudSessionSingles` に渡す：
デスクトップはブラウザで開き、終わったらメインウィンドウを前面に戻す（`main.kt` が collect する `activationRequests`）。Android は
Custom Tab で開き、アプリのタスクをその上に戻す（`bringAppTaskToFront`）。Apple は、Swift が `KeryxSdk.start` に渡す
`openLoginPage` / `closeLoginPage` クロージャ（コールバックスキームなしの `ASWebAuthenticationSession`）を包む。
ViewModel はアプリスコープの `single` として登録し、`koinInject()` で取得する。

### 記事リーダー（ネイティブ WebView）

`ui/home/ArticleDetailPane.kt` のリーダーは記事 HTML をネイティブ WebView（`ui/home/ArticleWebView.kt`）
（`io.github.kdroidfilter.webview`。ヘビーウェイトな AWT `SwingPanel` が実 OS のブラウザビュー
— Windows は Edge WebView2、macOS は WebKit、Linux は WebKitGTK — をラップしたもの）で描画して
おり、Compose が描画するテクスチャではない。ペインの生存期間中は `if` の下に置かず常時
無条件でコンポーズする — Compose Desktop の `SwingInteropContainer` はヘビーウェイトな
コンポーネントが追加・削除・移動されるたびに、このペインだけでなく**ウインドウ全体**を
再検証＋再描画するため。その帰結として、
描画すべき記事が無い状態（「記事未選択」「本文なし」）は Compose の `Text` ではなく、同じ
WebView **内部**の HTML として描画する（`presentation/article/ArticleWebViewHtml.kt` (`:shared`) の
`articlePlaceholderHtml`／`articleNoContentHtml`。実記事用の `wrapArticleHtml` と同じ
`<style>` ブロックを共有し、どの状態でも同じテーマ色で塗られる）。この共有 `<style>` ブロックは
`color-scheme`（`dark` か `light` のどちらか一方——`themeMode` から直接ではなく
`ArticleHtmlTheme.surface` 自身の輝度から `ArticleHtmlTheme.isDark` 経由で導く。リーダーは
`resolveDarkTheme` の入力にアクセスできないため）も宣言する——`light dark` 併記はしない。これに
より、ブラウザは自身のフォームコントロールとスクロールバーを OS の設定を独自に追従させるのではなく
アプリのテーマに合わせて描く。`::-webkit-scrollbar`（や `scrollbar-width`／`scrollbar-color`）の
ルールは一切定義しない——そもそもオーバーレイ・スクロールバーを描くエンジン（Android の
WebView、macOS/Linux の WebKit）では、そのいずれか 1 つでも定義するとブラウザはそれをやめ、
レイアウト幅を消費するクラシックなものに切り替わり、本文が狭くなる。詳細は `ui-guidelines`
スキルの「Scroll indicators」参照。（Windows の WebView2 は既定でクラシックなスクロールバーを
描くため、このルールをやめさせる対象がそもそも無いが、プラットフォームごとの例外にはせず
4 エンジン共通のルールとして扱う。）リーダー上部のツールバーも
同様に常時表示し、未選択時はボタンを非表示にせず無効化する。また、記事が選択されている間は
その記事のフィード名とファビコン（`FeedAvatar`）を表示し、`KeryxPaneTopBar` の `titleContent`
として空のタイトル枠に差し替わる——そのためツールバーの Compose 構造は状態によって変わるが、
*測定される高さ*は変わらない: 実際に高さを固定しているのは常在する `TooltipIconButton` の
アクション行であり、タイトル枠にどちらのコンテンツが組み込まれているかに関わらず、リーダー自身の
計測済みバウンズは状態間で常に同一に保たれる。
（ネイティブ iOS のリーダーはツールバーにフィード名を出さない——iPhone では 4 つの操作と並べると切れてしまうため。
フィード名は記事自身のヘッダーの署名行の先頭に、`articleMetaText` の `feedName` で、フィードのファビコン（`wrapArticleHtml` の `metaIconUrl`。WebView 自身が読み込む `<img>` で、失敗時は除去）の後ろに表示する。pager の各ページは
自分の行の `feed_id` から解決するので、All Feeds での隣接ページも自分のフィード名を表示する。macOS はツールバーの名前のまま。
Compose も同じプラットフォーム区分に従う: タッチ主体のプラットフォーム（Android）ではツールバーのタイトル枠を空のままにし、
`ArticleDetailPaneContent` が署名行にフィード名を表示する。各ページは `HomeViewModel.structuralFeeds` から作ったマップを
`feed_id` で引き、解決した名前とファビコンをキーにするため、無関係な feeds の更新でページの文書が作り直されることはない。
デスクトップはツールバーの名前のまま。）

**Android では `color-scheme` だけでは足りない。** `android.webkit.WebView` の既定スタイル
`Widget.WebView` は `scrollbars="horizontal|vertical"` を設定しており、そのルートフレームの
スクロールバーは描画エンジンではなく Android の**View フレームワーク自身**が描く——
`color-scheme` を含むいかなる CSS もそこには届かない。そのサムはプラットフォーム自身の
drawable で、ホストする Activity のテーマに対して解決された `?attr/colorControlNormal` で
ティントされる。そのテーマは `:androidApp` の `Theme.Keryx` で、プラットフォームの
`Theme.Material.Light.NoActionBar`（*OS* がダークモードのときは `values-night/` の `Theme.Material.NoActionBar`。
コールドスタートで白いウィンドウが一瞬表示されるのを防ぐためのもの）だが、アプリ自身のライト/ダーク設定は
OS とは独立している。何もしなければサムは常に
ライトテーマの暗いグレーのままとなり、ダークなリーダー背景の上ではほとんど見えない。
`platform/NativeWebViewScrollbar.kt` の `setNativeWebViewScrollbarColor` がこれを直接修正する:
Android（API 29 以降のみ——`setVerticalScrollbarThumbDrawable`／
`setHorizontalScrollbarThumbDrawable` はそれより前には公開 API の代替が無い）では、縦横両方の
サム drawable を `MaterialTheme.colorScheme.outline` で塗った単色の図形に差し替える——これは
`platform/ScrollIndicatorOverlay.kt` が記事一覧自身のインジケーターに使うのと同じ色ロールで、
ドキュメント中の他のすべてと同様にアプリ内テーマ（と Material You の動的パレット）に追従する。
`ArticleWebView` はこの色をキーにした `LaunchedEffect` で再適用するため、記事を開いたまま
テーマを切り替えても塗り直される。デスクトップ側の `actual` は no-op——WebView2/WebKit/WebKitGTK
は既に `color-scheme` から自身のスクロールバーを描いているため、他に何もする必要がない。

**iOS でも `color-scheme` だけでは足りない。** iOS のリーダーの `WKWebView` は透明
（`isOpaque = false`。最初のドキュメントが描画されるまでリーダー自身の背景を見せるため）で、
その場合 WebKit はスクロールインジケータのスタイルをページから決めなくなり、ダークのリーダー上に
暗いインジケータが残る。そのため `ArticleWebView.updateUIView` は更新のたびにアプリ内テーマから
`scrollView.indicatorStyle` を設定する（どちらにするかは `ReaderScrollIndicator` が決め、ダークテーマには
明るいインジケータ、ライトテーマには暗いインジケータを使う）。これにより、記事を開いたままのテーマ切替や、
スワイプのページャが到達するページにも反映される。macOS は何もしなくてよい——その `WKWebView` は
ウィンドウの appearance と `color-scheme` からスクローラを描くため。

**フィード本文はサードパーティのコンテンツであり、文書はそれに耐えるよう組み立てている。** 本文は
リッチマークアップを活かすため無加工で埋め込まれ、その上に記事自身のオリジンを指す `<base href>` が
付く。このため本文は配信元サイトのスタイルシートにも到達できてしまう — 本文が持つ
`<link rel="stylesheet">` からでも、本文中のスクリプトが `<head>` に追加したものからでも。この種の
スタイルシートは初回描画の一拍あとに届き、カスケード上は後ろに来るため、共有の `<style>` ブロックに
勝ってリーダーの体裁（余白・タイトル色・フォントスケール）を作り替えてしまう。
そこで `articleDocument` は
`<meta http-equiv="Content-Security-Policy" content="style-src 'unsafe-inline'">` を出力する。
`style-src` に URL ソースを一切書かないので外部スタイルシートは決して取得されず、一方
`'unsafe-inline'` によってアプリ自身の `<style>` ブロックと本文の `style=""` 属性は従来どおり効く。
`script-src` も `default-src` も**意図的に**書いていない — 本文のスクリプトと、それを必要とする SNS
埋め込み（上記のリンク横取りの記述を参照）はそのまま動き続ける。加えて、リーダー自身の**クローム**の
ルールは全宣言に `!important` を付けており、より低い詳細度からの上書き — メタ CSP を解釈しない
エンジンや、`'unsafe-inline'` では通ってしまう本文内のインライン `<style>` の通常のケース — に対して
硬くしている。ただしこれは硬化であって隔離ではなく、効くのはここに列挙した宣言に対してだけである。
どのルールも `!important` を付けていないプロパティ（`.article-title { display: none !important }` は
タイトルごと消してしまう）はそのまま通り、同等以上の詳細度を持つ本文側の `!important` ルールは、
本文が `<style>` ブロックより後ろに来る以上、出現順で勝つ。本文そのものを封じ込めるには
サニタイズか描画境界の分離が必要で、[known-issues.ja.md](known-issues.ja.md) の
「本当の修正に必要なこと」を参照。クロームに限っていること自体は意図的で、本文コンテンツ向けの
ルール（`a`、`img`/`video`/`iframe`、`table`、`td`/`th`）は素のままで、記事筆者自身の `style=""` が
引き続き勝てる。

`ArticleWebView` は `webSettings.desktopWebSettings.dataDirectory` も明示的に設定しており、
`AppDirs.cacheDir()` 配下の `webview` サブディレクトリを、デスクトップ 3 OS すべてに同一に適用している
（OS 分岐なし）。デフォルトの `null` のままだと WebView2 は実行ファイルの隣に自分のデータフォルダを
作ろうとし、その場所が書き込み不可の場合は Access Denied で失敗する（この生成失敗の例外が uncaught の
まま伝播し、ライブラリの生成リトライタイマが止まらなくなることが、クリック時にアプリ全体がフリーズする
原因でもあった）。

**文書はビューの準備ができしだい読み込ませ、画面に出るまで確かめる。** 文書の読み込みはこの読み込ませ
だけである。ライブラリは自分の状態の content にあるものを読み込むため、その状態は content を持たずに作る
（`newReaderWebViewState`、`WebContent.NavigatorOnly`）。HTML をライブラリにも渡していたときは、どの文書にも
マーカーのない 2 回目の読み込みが走って 1 回目のサブリソース取得を打ち切り、それが後から終わると下記の確認が
もう一度読み込ませていた。ビューの準備ができたとみなすのは（`platform/ReaderWebViewReadiness.kt` の
`isReaderWebViewReady`）、デスクトップではライブラリのポーリングがネイティブビューの準備完了を見たとき
（`Initializing` を過ぎたとき）、Android ではライブラリが `android.webkit.WebView` を作った時点である。Android の
読み込み状態はページの読み込みが始まるまで `Initializing` を離れないため。`shouldLoadArticleHtml` は、
ビューの準備ができていれば `Finished` を待たずに新しい文書を読み込ませる。表示中の記事が自分で
遷移を始め続けている間（スクリプトが `location` を設定する場合）はネイティブビューが読み込み中のままになり、
`Finished` を待つ判定では次の文書をまったく読み込ませなかったため。こうした遷移は進行中の文書の読み込みも
止めるが、ライブラリはそれを何も報告しない（読み込み中のフラグは立ったままで、URL はどちらも `about:blank`）。
そこで `ArticleWebView` は各文書に、その読み込みごとに一意のマーカー（`readerDocumentMarker`。画面上の文書と
衝突しうる HTML のハッシュではない）を入れた `<meta name="keryx-document">` を付け、
読み込ませてから 1 秒ごとにページからその値を読み戻す。まだ画面に出ていない文書は、`:shared` の
`READER_DOCUMENT_RELOAD_LIMIT` 回まで読み込ませ直す（`presentation/article/ReaderDocumentLoad.kt`。SwiftUI の
リーダーも同じ規則に従う）。1 ミリ秒ごとに `location` を設定するスクリプトを含む記事でデスクトップ版を実測した
ところ、素早い切り替え 150 回中、新しい選択の下に前の記事が残ったのは修正前 4 回、修正後 0 回だった。

**リーダーの読み込み表示。** どちらのリーダーも、読み込ませた文書のパースがまだ済んでいない間は不確定の
進捗表示を出す（external-spec §9「リーダーの読み込み表示」）。規則は `:shared` の
`presentation/article/ReaderLoadingIndicator.kt` にある: 表示するのは、現在の文書がまだパースされておらず
——`document.readyState` が `"loading"` を過ぎた、つまり `DOMContentLoaded` であって load イベントではない
ので、画像の読み込みが続いていても残らない——その読み込み開始から `READER_LOADING_INDICATOR_DELAY_MS`
（300 ms）以上たった間だけで、速い読み込みでちらつくことはない。後勝ちで、新しい文書ごとにトークンを
発行し、「パース済み」の合図は現在のトークンのものだけを受け付けるので、前の文書についての遅れた合図が
次の文書のバーを消すことはない。リーダーが諦めた文書（読み直しの回数を使い切った、または WebContent が
再び落ちた）は放棄扱いになり、その場合もバーは消える。
- **本文が届く途中の間は表示を続ける。** 記事の本文がまだ読み込まれていない間に表示する文書——空の本文の上に
  ヘッダーだけを載せた文書（Compose のリーダーと macOS のリーダーで、`ReaderContent.Header` と、本文の控えが
  まだないページャーのページ）、または iOS のページャーでは文書なし（ページはリーダーの背景だけを表示する）——は、
  パースしても待ちを終わらせない: インジケーターは現在の文書のパースが済んだかと、本文をまだ待っているかを
  別々に持ち、どちらかが成り立つ間、同じ遅延の後に表示する。同じ記事について要求された本文の文書は読み込みの
  開始時刻を引き継ぐ（`documentRequested` の `articleId` / `bodyPending`）ので、本文が届いても遅延はやり直さない。
  本文が来ないと分かった時点で待ちは終わり、文書のパースが済んでいればバーは消える: 選択の読み込みが失敗した
  （`ReaderContent.Header.bodyPending` が false。`HomeViewModel` の失敗した記事 id から決まり、記事を選び直すと
  消える）、またはページャーのページの控えの読み込みが失敗したか、表示できる行を見つけなかった
  （`ArticleContentCache.unavailable`、`HomeViewModel.articleContentsUnavailable` として公開。そのページの
  本文が再び要求されると記事はそこから外れ、ページはその新しい読み込みを待つ）とき。両方の
  ページャーはページの待ちを `:shared` の `readerPageBodyPending`（`presentation/home/ReaderPaging.kt`）で決める。
  ページの最初のフレームから、本文が揃うか、そのページが従う読み込みが本文なしで終わるまで待ち中になる。
  選択中のページは選択自身の読み込みだけに従うので、同じ記事の控えの読み込みが以前に失敗していても、選択の
  読み込みが続いている間は待ちを終えない。控えの `unavailable` が止めるのはそれ以外のページだけである（選択の
  読み込みが表示できる行を見つけなければカーソルが元に戻るので、そのページはもう選択中ではなく、再び控えに
  従う）。文書は変わらず
  待ちだけが変わったときは、リーダーが `bodyPendingChanged` でインジケーターに伝える（読み込み失敗後に記事を
  選び直して true になったときは、遅延をやり直す）。古いトークンの合図は無視する。Compose では
  `ReaderWebViewHost` がすでに push した文書についてだけそうし（後から push する文書は最新の値を自分で読む）、
  `trackReaderDocumentParse` は本文待ちの間、パース後も表示の予定を残す。SwiftUI では
  `ArticleWebView.Coordinator` が文書のない iOS のページを読み込み中として数え（`awaitBody`）、本文が来ないと
  分かれば——パースされる文書はもうない——放棄する。控えが捨てられた後も組み立て済みの記事を表示し続ける
  ページには、インジケーターを重ねない。
- **Compose（デスクトップ、Android）。** `ArticleWebView` は文書のパースが済むまでの間だけ、
  `READER_DOCUMENT_PARSE_POLL_MS`（100 ms）ごとに `READER_DOCUMENT_STATE_PROBE`——読み込みのマーカー（読み込み
  確認が読むのと同じ `<meta name="keryx-document">`）と `readyState`——でページに問い合わせる
  （`trackReaderDocumentParse`）。答えはマーカーが現在の読み込みのものであるときだけ数える。バーはペインが
  リーダーのツールバー下端に重ねて、ツールバーの範囲内に描く（`ui/home/ReaderLoadingBar.kt`、M3 の
  `LinearProgressIndicator`）。デスクトップのリーダーは Compose が上に描けない重量級の `SwingPanel` であり、
  専用の行を設けるとリーダーが動いてしまうため。リーダーの Web ビューは表示状態を `LocalReaderLoadingReport`
  経由で、画面上のページである（`active`）間だけ報告するので、狭いレイアウトのカルーセルでは読み込み中の隣の
  ページがバーを出すことはない。報告には持ち主があり、画面から外れたページが、入れ替わったページの報告を
  消すことはない。Linux arm64 のフォールバック（`ArticleContentView`）は何も報告せず、バーも出ない。
- **SwiftUI（macOS、iOS）。** リーダーのほかのスクリプトと同じコンテンツワールドで文書の開始時に動く
  `WKUserScript` が、`DOMContentLoaded` で（文書がすでに `loading` を過ぎていればすぐに）メッセージを送る。
  ハンドラは弱参照のプロキシ経由で保持し、ビューの破棄時に取り除く。このスクリプトは前の記事の文書を含め、
  ビューが表示するすべての文書で動くので、`ReaderLoadingProgress`（`appleApp/Keryx/Home/`）は現在の読み込み
  自身の遷移がコミットした後のメッセージだけを受け付け、読み込みのたびに（再試行も含めて）受付を閉じ直す。
  ページが `DOMContentLoaded` をリスナーに届かせない場合に備え、遷移の `didFinish` も代わりに使う。
  `ReaderPageView` はページに `ProgressView` を重ねる——macOS では上端に線形のもの、iOS では上部中央、ツール
  バーのすぐ下に円形のスピナー（iOS の不確定の線形 `ProgressView` はアニメーションせず、薄い静止したトラックに
  しか見えないため）。そのため iOS のページャーでは各ページが自分の
  状態を表示し、見えるのは画面上のページのものだけになる。

**記事の本文より先にヘッダーを表示する。** フィードの本文はエンジンの最初の描画を遅らせることがある——
本文の先頭にあるブロッキングの `<script src>` は、スクリプトが実行されるまで WebKit に何も描かせない。
リーダー自身のタイトルも含めてである（iOS シミュレーターで計測: 8 秒かかるスクリプトでリーダーは 8 秒間
まるごと空白だった。Android の Chromium はそれでも約 0.5 秒でヘッダーを描いた）。そこでリーダーの Web ビューは、
本文のある文書を持つ**別の記事**に切り替わるとき、まずその記事のヘッダーだけ——空の本文の上のタイトル・
署名行・日付。本文の読み込み中にリーダーが表示するのと同じ文書（Compose ではアプリ自身の小さなスクリプトを
加える。下記）——を読み込み、ヘッダーが**描かれて**から記事自身の文書を読み込む。ヘッダーにはフィードの内容が
ないので数フレームで描かれ、次の文書が自身の最初の描画を遅らせている間、WebKit はその描画を画面に残す
（ナビゲーションをまたいだ描画の保持。iOS シミュレーターでは、本文が置き換えるまでの 8 秒間ずっとヘッダーが
表示されていた）。パースではなく描画を待つことがこの仕組みの要である: ヘッダーのパースが済んだ時点で
読み込むと、WebKit が一度もヘッダーを描かないうちに記事の文書がそれを置き換え、リーダーは以前と同じく
空白のままだった。「描かれた」とは `DOMContentLoaded` の後にアニメーションフレームを二つ経たことである——
一つ目のフレームのコールバックはそのフレームが描かれる前に、二つ目のものは一つ目が描かれた後に走る。
この定義は `:shared` の `readerAfterPaintScript`（`presentation/article/ArticleWebViewHtml.kt`）一か所にある。
判断は `:shared` の `presentation/article/ReaderHeaderBeforeBody.kt`
（`readerShowsHeaderBeforeBody`。両 UI とも `ReaderHeaderBeforeBody` を通して使う）にある: そのビューが
最後に渡された記事とは別の記事の文書であり（何も読み込んでいないビューは空白なので別の記事として扱う）、
その文書に本文があり、かつビューが画面上にあるときだけ。同じ記事の再描画（テーマやフォントの変更、本文の読み込み中のヘッダーを
本文入りの文書が置き換えるとき、コンテンツプロセスが落ちた後の読み直し）は直接読み込み、プレースホルダーと
「本文がありません」の表示も、どのみちすぐに描かれるので直接読み込む。
- **後勝ちで、文書が読み込まれないまま残ることはない。** ヘッダー段階ごとにトークンがあり、新しい文書が
  来ると古いトークンは無効になるので、別の記事が選ばれた後に描かれたヘッダーが前の記事の文書を
  読み込むことはない。トークンは一度しか受け付けないので、どちらの終わり方が先に来ても文書の読み込みは
  一度だけになる。段階が終わるのは、ヘッダーが描かれたときか、リーダーがヘッダーを待つのをやめたとき——
  `READER_HEADER_PAINT_TIMEOUT_MS`（2 秒）たっても描かれない、ヘッダーの読み込みを諦めた（読み直しの回数を
  使い切った）、読み込みが失敗した、コンテンツプロセスが落ちた——で、いずれの場合もすぐに文書を読み込む。
  ヘッダーのパースや読み込みの完了では段階は終わらない: どちらも描かれたことを意味しないからである。
- **画面外のビューは文書を直接読み込む。** エンジンは誰にも見えないビューではアニメーションフレームを
  走らせないので、そこで読み込んだヘッダーは描画を報告せず、段階はタイムアウトまで文書を待たせるだけになる——
  誰もヘッダーを見ないまま、隣のページを先読みする意味である先行時間を削ってしまう。そこで
  `readerShowsHeaderBeforeBody` はビューが画面上にあるかどうかを受け取る: Compose のリーダーは `active`
  （カルーセルの隣のスロットでは false）を、SwiftUI のリーダーは Web ビューがウィンドウ内にあるかどうか
  （`webView.window != nil`。画面外で保持・作成された iOS のページャーのページは含まれない）を渡す。記事は
  そのビューに渡されたものとして記録するので、隣のページが同じ記事のまま画面に入っても何も読み直さない。
  段階の途中で画面外に出たビュー（あるいはその間に隠れたウィンドウ）は描画を報告せず、タイムアウトが段階を
  終える。
- **カルーセルの隣のページは表示中のページを待つ（Android）。** 表示中のページはヘッダーが描かれてから文書を
  送るので、隣のページがすぐに送るとそちらのリクエストが先に始まる。両方が同じ URL のスクリプトを読むと、
  エンジンは後のリクエストを先のものの完了まで待たせるので、ユーザーが開いた記事が隣のダウンロードを待つことに
  なる。そこで狭いレイアウトのカルーセルでは、本文のある記事を渡された隣のページは、表示中のページが今の選択の
  文書をまだ送っていない間、その記事のヘッダーだけを送って文書を保留する。保留は、表示中のページが文書を
  送ったとき、自分が画面に入ったとき、または `READER_NEIGHBOUR_HOLD_TIMEOUT_MS`（3 秒。ヘッダー段階より長いので、
  描かれないヘッダーでも表示中のページが先になる）が過ぎたときに終わる。代償として、記事を開いた直後は隣のページの
  読み込み開始が少し遅れ、その間に隣へスワイプするとヘッダーのあとに本文が出る。選択が変わる前に隣のページが
  始めていたリクエストは止めない。読んでいた位置に戻る文書（`ReaderScrollRestoration.hasPositionFor`。レンダラーが
  落ちた後の読み直し、プロセスが終了させられた後の復元）も保留しない。遅れて読み込むと、スワイプで画面に入った
  ときにまだ読み込み中のことがあり、そこで最初に触れると復元が終わってしまうからである。その間に、残るページが戻る
  位置なしで同じ記事を読み直す場合（先頭にいるときにレンダラーが作り直された、など）は、新しい先読みと同じく保留
  する。そのリクエストも同じように競合するからである。表示中のページが一度送れば、その選択は決着したままなので、
  あとの描き直し（テーマや文字サイズの変更）で保留されることはない。
- **読み込み表示はヘッダーではなく文書を対象にする。** 遅延はヘッダーを読み込んだ時点から数え、表示を消すのは
  文書自身のパースだけで、ヘッダーの何によっても消えない。
- **スクロール位置は文書のもの。** `ReaderScrollRestoration` に文書を伝えるのは文書そのものを読み込むときで、
  ヘッダーのときではない。プロセスが終了させられた後に復元する位置は文書に提示され、ヘッダーの読み込み完了が
  それを使ってしまうことはない。
- **Compose（デスクトップ、Android）。** `ReaderDocument` は `articleId` と `headerHtml`（`readerDocument` が
  本文のある文書にだけ作る）を持ち、`ReaderDocumentPusher`（`ui/home/ReaderHeaderPush.kt`）がヘッダー、続いて
  文書を、それぞれ独自のマーカーを持つ別々のプッシュとして送るので、`verifyReaderDocument` はそれぞれを
  確かめる。ヘッダーの文書は `:shared` の `wrapArticleHeaderHtml` が作り、そのインラインスクリプト
  （`readerAfterPaintScript`）が描かれた時点で `<html>` に `READER_PAINTED_ATTRIBUTE`（`data-keryx-painted`）を
  付ける。リーダーの CSP はスタイルしか制限しないので、アプリ自身のインラインスクリプトは動く。
  `awaitReaderHeaderPaint` は、`trackReaderDocumentParse` が `readyState` を問い合わせるのと同じく、ヘッダーの
  マーカーとその属性を問い合わせ（`READER_DOCUMENT_PAINT_PROBE`、`isReaderDocumentPainted`）、タイムアウトで
  打ち切り、その間も読み込み表示の出現を担う。別のプッシュのマーカーを持つ答えは数えず、プッシャーは現在の
  トークンについてだけ段階の終わりを受け付ける。`verifyReaderDocument` がヘッダーを諦めたときも文書を送る。スクロールの復元は、ヘッダーが文書を送った後で `Finished` を報告することがあるため、
  まずキーのプローブで画面上のページが文書のマーカーを持つことを確かめる。`ReaderHeaderBeforeBody` は
  レンダラーのキーの外に置くので、レンダラーが落ちて作り直した WebView は同じ記事の文書を直接読み直す。
  Android のカルーセルの各スロットは単一のリーダーと同じ規則に従う: 判断はスロットそれぞれの Web ビューにあり、
  アクティブでないスロットは画面外なのでヘッダー段階を通らない。ヘッダー段階を通るのは、アクティブなスロットが
  別の記事に切り替わるときだけである。隣の保留は `ReaderOnScreenSettlement`（`ui/home/ReaderNeighbourHold.kt`）が
  担う: カルーセルが選択ごとに 1 つ作ってスロットに渡し、表示中のページは、最後に送った文書が今の文書で本文の
  待ちもないとき（`readerOnScreenSettled`）にそれを決着させ、保留中のスロットは `awaitReaderNeighbourRelease` で
  待つ。この関数は、条件が成り立ったのを見たその場で、中断を挟まずに `ReaderDocumentPusher.release` を呼ぶので、
  その間に選択が変わっても見落とさない。新しい選択の決着オブジェクトは選択を変えるのと同じ
  コンポジションでスロットに届くので、どのスロットも前の選択のものを読まず、リクエストのたびに前の保留の
  トークンは失効する。Linux arm64 のフォールバック（`ArticleContentView`）は
  Compose で描くので影響しない。
- **SwiftUI（macOS、iOS）。** `ReaderDocument` は `articleId` と `headerHtml` を持ち、
  `ArticleWebView.Coordinator.show` はヘッダー、続いて文書を、`ReaderNavigationGate`・`ReaderDocumentLoad`・
  WebContent プロセスの復旧がすでに管理している同じ `load` で読み込む。各文書のパースを読み込み表示に伝える
  ユーザースクリプト `parseReporter` は、「描かれた」メッセージも送る（ここでも `readerAfterPaintScript`。
  リーダー自身のコンテンツワールドで走るので、ページのスクリプトは送れない）。`ReaderHeaderStage`
  （`appleApp/Keryx/Home/`）は、`ReaderLoadingProgress` が文書のパースに対してするのと同じく、ヘッダー自身の
  遷移がコミットした後にだけそのメッセージで段階を終えるので、前の文書が報告した描画は数えない。新しい文書は
  段階のトークンを無効にするので、もう現在のものではないヘッダーの描画が届いても何も読み込まない。ヘッダーの
  パースや `didFinish` では段階は終わらず、タイムアウトは `Task` で測る。失われたヘッダーの読み込みはほかの文書と同じく読み直し、回数を使い切ると
  代わりに文書を読み込む。ヘッダー段階の途中で WebContent が落ちたときは段階を終え、戻ってくるのは文書そのもの
  になる。復元は現在の読み込み自身のコミット済みの遷移の `didFinish` でだけ行うので、ヘッダーの読み込み完了が
  それを適用することはない。iOS ではページャーの各ページが一つの記事で、最初の文書が本文入りの文書なので、
  本文がすでにある時点でウィンドウ内にあるページはヘッダー段階を通り、ウィンドウ外で作られたページは文書を
  直接読み込む。

**Android がバックグラウンドでプロセスを終了させても、読んでいた位置は残る。** `ArticleWebView` は
ネイティブビューの縦スクロール位置をスクロール可能な高さに対する割合として記録し
（`platform/NativeWebViewScroll.kt` の `observeNativeWebViewScroll`。`android.webkit.WebView` 自身のスクロール・
タッチ・マウスホイール・キーのリスナーを使う）、それが属する文書をキーにして `rememberSaveable` で保存する
（キーは HTML のハッシュ。読み込みガードが記事 id ではなく文書で比較するのと同じ理由）。プロセスが復元されると、
その位置はその文書が最初に読み込まれたときに提示される — 先に別の文書（本文の読み込み中に表示する
プレースホルダー）が読み込まれても提示は残る — そして `loadingState` が `Finished` になった時点で適用し、
内容が伸びる間（画像の到着など）`READER_SCROLL_SETTLE_WINDOW_MS` まで適用し直す。ユーザーがタッチ・スクロール・
キー入力をした時点ですぐにやめる。この規則は `:shared` の `presentation/article/ReaderScrollRestoration.kt` にあり、
SwiftUI のリーダーも同じものに従う。`ui/home/ReaderScrollRestoration.kt` にはその `Saver` だけを置き、これは
別の形の保存値（古いビルドのもの）を位置なしとして復元する。TalkBack のタッチ探索が有効な間
（`isNativeWebViewScreenReaderActive`）は、読み込み完了時に 1 回だけ位置を適用し、適用し直さない: TalkBack 自身による
ページ内のスクロールはビューのどのリスナーにも届かないのでリーダー自身のスクロールと区別できず、適用し直すと
そこから引き戻してしまうため。動作中のアプリでは何も変わらず、同じビューで別の文書を表示すれば先頭から始まる。デスクトップの `actual` は
何もしない — `WryWebViewPanel` はスクロール位置を公開しておらず、そもそもウィンドウが開いたままプロセスが
終了させられることがない。

**Android のレンダラーが落ちても、アプリごと落ちずにリーダーを作り直す。** Android の WebView のレンダラーは
別プロセスで、OS が（メモリ不足で）終了させたりクラッシュしたりすることがある。それをホストしていたすべての
WebView で `WebViewClient.onRenderProcessGone` が true を返さないと、Android はアプリのプロセスも一緒に終了させる。
WebView ライブラリ自身のクライアント（`gradle/libs.versions.toml` の `composewebview` のバージョン）はこのコールバックを
実装していないため、`ArticleWebView` は
ライブラリに `factory`（`platform/ReaderWebViewFactory.kt` の `readerWebViewFactory`）を渡す。その Android の
`actual` は `WebView` のサブクラスを作り、ライブラリが設定するクライアントを、ライブラリの 5 つのコールバックを
委譲しつつ `onRenderProcessGone` を加えたクライアントで包む。これはレンダラーの終了を通知して true を返す。
レンダラーが落ちた WebView は再利用できないので、`ArticleWebView` は新しい `key` でそれを作り直す — HTML を
読み込み直し、上記と同じ `ReaderScrollRestoration` で読んでいた位置に戻す。レンダラーはリーダーのすべての
WebView で共有されるので、カルーセルの各スロットがそれぞれ自分の WebView を作り直す。このサブクラスは、
ライブラリ自身がこのコールバックを扱うようになれば不要になる。デスクトップの `actual` は null を返し、
ライブラリ既定の factory を使う。

**狭いレイアウトではリーダーは `HorizontalPager` になる**（`ui/home/ArticleDetailPane.kt`。
commonMain 共有のコンポーザブル） — 水平ドラッグで次/前の記事へ移動し、画面に出ているページの
両隣は実際にマウントされた `WebView` であり、それはページャ自身の item content ではなく
`ArticleWebViewCarousel` 経由で描画される（理由は下記）。`PaneLayout.Triple`（デスクトップの全ウインドウと、
横持ちの大型タブレット）は上で述べた単一の無条件コンポーズのリーダーのままで、2 つの形態の分岐は
`readerPaging != null && selectedRow != null && isTouchPrimary` の 3 つすべてを見る——`readerPaging`
単独ではない。`selectedRow`（`HomeViewModel.selectedArticleRow`。選択した瞬間に最新になる）が null でないことを
見るのは、paging データはあるがまだ何も選択されていない
`PaneLayout.Dual` のリーダーを、ページャがたまたま最後に表示していた記事のままにせず、
プレースホルダの HTML に留めるため。`isTouchPrimary` をここでもう一度見ているのは、
`ArticleDetailPane`（ViewModel 側のラッパー）がタッチ主体のプラットフォームでしか
`readerPaging` を組み立てないにもかかわらず——レイアウト確定前の過渡フレームではデスクトップでも
`PaneLayout.Single` に解決され得るためで（`HomeScreen` 自身の `BoxWithConstraints` に関する
コメント参照）、重量級ページャを実際にマウントするかどうかを決めているのはこのコンポーザブル
自身なので、この不変条件は呼び出し元だけでなくここでも保たれている必要がある。

`ArticleSwipeNavigation` と `ArticleReaderPaging` は同じ「null = `PaneLayout.Triple`」のシグナル
だが、前者が意図的に安定した `remember` 済みのコールバック束であるのに対し後者は記事のロードに
応じて変化するデータを運ぶため、別パラメータに分けてある——`ArticleDetailPane` は自身の組み立てを
`remember(pages, contents, selectedRow, loaded)` で包み、記事の書き込みのたびにリーダー全体を再コンポーズ
しないようにしている。シグナルが `onNavigateUp` ではなく `swipeNavigation` なのは、
`PaneLayout.Dual` ではリーダーに戻るボタンが無い（`onNavigateUp` が `null`）がスワイプは有効で
なければならないため（下記「Home's adaptive pane layout」参照）。

**`HorizontalPager` 自身は `WebView` を一切描画しない — スクロール物理演算・スナップ・確定検知
（`pagerState.currentPage` / `currentPageOffsetFraction` / `settledPage`）を駆動するためだけに
不可視のまま組み込まれている**。その item content は空の `Box` である。ページャと並んで組み込まれる
きょうだいの `ArticleWebViewCarousel` こそが、実際に 3 ページを表示している本体である:
`ARTICLE_READER_SLOT_COUNT`（3）個の常時生存する `ArticleWebView` を固定の呼び出し位置で
無条件にコンポーズし続ける — 上記の `PaneLayout.Triple` リーダーで使っている「一度コンポーズしたら
`if` の裏に置かない」という同じ発想である — そして、不可視のページャが示す位置へ、手作業（ジェスチャー
自身のラバーバンドと同様にレイアウト時に読む、ラムダ式の `Modifier.offset`。`pagerState.currentPage`/
`currentPageOffsetFraction` を読む）で追従させる。`slotIndex` は各スロットに、3 を法として同じ剰余を
持つページ index を割り当てる。連続する 3 つの index は常に 3 つの異なる剰余に落ちるため、確定ページと
両隣は必ず別々のスロットになり、隣のページへ一歩進んでも 3 つのうち高々 1 つのスロットしか
再割り当てされない。

この分離が存在する理由は、*ページャ自身の* 遅延コンポーズされる item スロットに直接 `WebView` を
持たせる — 本コードの以前のバージョンはそうしていた — と Android でちらつきが出たためである:
`LazyLayout` は、ページが `beyondViewportPageCount` を超えて外れた瞬間にそのコンポジション（と、その
内側にある `AndroidView` でホストされたネイティブビュー）を破棄し、そのページが範囲へ再び入ると
ゼロから作り直す。その再生成は実際の `android.webkit.WebView` を（Compose のコンテンツだけでなく）
丸ごと破棄・再構築し、一瞬何も表示しなくなる——実機でのフレーム単位のキャプチャで確認済みで、
前方スワイプでは毎回再現し（後方では決して起きず、最終記事でも起きない）、これは Compose Foundation
自身のページャの prefetch/破棄がたまたま両方向で非対称であることに起因する。Compose の
cache-window prefetch フラグ（`ComposeFoundationFlags` の `isCacheWindowForPagerEnabled`）を無効化
しても直らなかった — 破棄・再生成のサイクルはその特定の prefetch 戦略ではなく `LazyLayout` の
item 破棄そのものに内在するものだった。`ArticleWebViewCarousel` は、そもそも `WebView` を遅延コンポーズ
の範囲の外に置くことで、この仕組み全体を迂回している。

この（今は不可視になった）ページャと、その状態を読み取るカルーセルについて、次の 4 点は挙動を支える要である。

- **`slotIndex` による 3 を法とした剰余の割り当て。** 「スワイプで離れて戻ると元の位置に戻る」を
  今支えているのはこれであって `beyondViewportPageCount` ではない: 確定ページを保持している物理
  スロットは、ユーザーが隣へ一歩進んで戻ってきても（位置を変えるだけで）そのページを保持し続ける。
  1 歩の移動では常に「もう片方」のスロットしか再割り当てされないためである。制限は以前と同じ
  （2 記事離れて戻ると位置は失われる——スロットは新たに範囲へ入ってきたものへ再割り当てされ、
  内容を読み込み直す。記事一覧へ戻った場合やレイアウトが変わった場合も同様で、それらはペインごと
  アンマウントされるため）。ページャを使わないデスクトップでは読み位置は一切復元されない。
  なお、リストの端では 1 つのスロットが割り当てを持たず解放される（何も emit しないスロットは
  Compose がコンポジションごと破棄するため）。ただしそのスロットが保持しているのは確定ページから
  2 ページ以上離れたページだけなので、画面上のもの（およびスワイプ 1 回で出るもの）が破棄されることは
  なく、保存対象の読み位置が失われることもない。
- **不可視のページャに設定された `beyondViewportPageCount = 1`。** カルーセル自身のスロット割り当ては
  この値を読まないため、もはや読み位置を保存しているのはこれではない——しかし、この分離より前から
  ある他のテストが検証しているページャの*それ以外*の内部挙動（先行コンポーズのスケジューリング、
  `key` が一覧の変化時に依拠する `LazyLayoutKeyIndexMap` ベースの再マッピング）を、この分離によって
  できるだけ変えないために、あえてそのまま残してある。
- **`userScrollEnabled = false`。** Android の `WebView`（`AndroidView` 経由で埋め込まれる）は
  通常の in-tree ビューだが、タッチ入力を自分自身で消費し、Compose の nested scroll にも参加
  しないため、ページャ自身のジェスチャー処理とぶつかる。代わりに、`platform/NativeMenu.android.kt`
  の長押しや `ui/home/FeedListDragGestures.kt` の並べ替えドラッグと同じ方式で調停する:
  `ui/home/ArticleSwipeNav.kt` の `pointerInput` ループが `PointerEventPass.Initial`（この祖先
  ノードに WebView 側の interop 処理より先に届くパス）を監視し、水平方向が確定するまで一切
  consume せず、確定後はページャ自身を駆動する。ユーザースクロールを無効にすると
  ページャ自身のアクセシビリティ・スクロールアクションも消えるが、それは
  `articleSwipeAccessibilityActions` が既に代替している。プラットフォーム標準のオーバースクロール
  表現も出なくなるため、リストの端を指すドラッグ用に、リーダーは自前のラバーバンド
  （`swipeDragOffset`。ページャ全体への単純な `Modifier.offset`）を持ち続けている。
- **`key` はページ index ではなく記事 ID。** 同期マージ・フィード更新・「未読のみ」の切り替えは、
  ページャの下で一覧を並べ替える。`ui/home/ArticlePagerSync.kt` が選択とページの同期を両方向とも
  持ち、自身の `@Composable` である `ArticleReaderPagerSync` がそれを配線する:
  - **確定 → 選択**（`settledPageSelects`）は、`ArticleSwipeController` 自身がそのページを
    「確定したスワイプの遷移先」として記録していた場合（`pendingSelectionPage` /
    `consumePendingSelection`）にだけ、`HomeViewModel.selectArticle`（既読化するのはここ）へ昇格
    させる。`PagerState` は一覧がその現在ページより縮んだとき自身の現在ページをクランプする
    ——検索、同期マージで記事が表示されなくなる（削除済みでスターなし）、「未読のみ」が今読んだばかりの
    記事を隠す、など、
    スワイプが一切絡まないケースで起こる——このゲートが無ければ、そのクランプはクランプ先に
    たまたま来た記事を選択し既読化してしまう。未選択のときにも何もしないので、`PaneLayout.Dual`
    で一覧に触れないままページ 0 に居るリーダーが、勝手に先頭記事を開いてしまうこともない。
  - **選択 → ページ**（`pageIndexToRestore`）は、他所で行われた選択（記事一覧・J/K・リーダー
    自身のアクセシビリティアクション）に追従し、一覧が下で変化したときにページャを再アンカーする。
    `ArticleSwipeController.gestureInProgress` が `true` の間は手を出さない。このゲートが見るのは
    `PagerState.isScrollInProgress` ではなくこのフラグである: コントローラは最初に確定した
    ドラッグサンプルから settle/turn アニメーションの終了まで一貫してこれを保持するが、
    `isScrollInProgress` は指を離した直後・アニメーション開始前の間隙で既に false になって
    しまっており、その間もスワイプはまだページャを掌握している。

  どちらの方向も、`key` と同じ理由で index ではなく ID を比較する。

**ジェスチャーはドラッグ 1 回につき 1 つのスクロールセッションでページャを駆動し、ポインタサンプル
ごとに `scrollBy` を呼ぶことはしない。** `ScrollableState` の変更は `MutatorMutex` を経由するが、
これは直列化ではなく、進行中のミューテーションの**キャンセル**を行う——サンプルごとに `scrollBy`
を呼ぶと、前のミューテーションがキャンセルされている間に届いたサンプルのデルタが黙って失われる。
ページャのスクロールは相対デルタなので（旧実装の `Animatable.snapTo` は絶対値だった）、失われた
デルタは二度と戻らず、コンテンツが指からずれていく。代わりに `ArticleSwipeController.onDragStart`
は 1 つの `PagerState.scroll { }` セッションを開き、`Channel` 経由でデルタを流し込み、
`onDragEnd`/`onDragCancel` で初めて閉じる。続く settle/ページ送りアニメーションはまずこの
セッションの終了を待ってから走るので、開いたままのセッションと競合しない。セッションをジェスチャー
の間ずっと開いたままにすることは、`PagerState.isScrollInProgress` がドラッグ中に false へ落ちる
のを防ぐことでもあり、これが上記の `gestureInProgress` をこれとは別に追跡しなければならない理由
でもある。

各ページの本文は `HomeViewModel.requestArticleContent` が供給し、これは
`presentation/home/ArticleContentCache.kt`（`:shared`。`HomeViewModel` に直書きするのではなく、独立してテストできる
小さな協力オブジェクト）に委譲する。`getArticleById` による純粋な読み取りを、`Articles` の全列
ではなく `ArticleReaderRow`（`domain/ArticleRepository.kt`）に射影したうえで `articleContents`
（上限 `ARTICLE_CONTENT_CACHE_LIMIT`、古いものから追い出し）へ格納する——全列には本文の
HTML 除去済みコピーである `search_text` も含まれ、リーダーはそれを一切読まない。**本文のロードは
選択ではない**: 既読化するのは `selectArticle` だけなので、隣のページは「開いた」ことにならずに
描画される。キャッシュは選択中の記事をあえてスキップしない——`presentation/home/ReaderPaging.kt`（`:shared`）の
`readerContents` が選択の正本をキャッシュより手前にマージするが、キャッシュ自身も自分のコピーを
保持し続けており、これが選択が隣へ移った後も、直前までスワイプで見ていたページを（空白化・
再読み込みさせず）描画され続けさせている。`readerPages` は一覧側の対になる仕組みで、選択中の
記事がまだ `pagerArticles` に載っていない（この Flow は `Eagerly` ではなく `WhileSubscribed` な
ので最初は空——後述）、あるいはちょうど表示されなくなった（削除済みでスターなし）場合、ページャは空のページャと
埋まったページャを切り替える代わりに、選択だけから合成した 1 ページのリストを描画する
（切り替えるとその 1 ページの `WebView` が破棄・再構築されてしまう）。`HomeViewModel.pagerArticles`
が兄弟の `Eagerly` と違って `WhileSubscribed` なのは、これを購読するのがリーダーのページャだけ
（＝タッチ主体のプラットフォームの狭いレイアウトだけ）だから。`ArticleContentCache` は
リーダーがコンポジションを離れると（`ArticleDetailPane` の `DisposableEffect`）
`HomeViewModel.clearArticleContents` 経由で空になるので、長い閲覧セッションがページ送りした
すべての本文を ViewModel の寿命いっぱい抱え続けることはない。

隣接ページの本文をロードするということは、ユーザーがまだスワイプしていない段階でその画像・
埋め込み・スクリプトが取得・描画されることを意味する——`external-spec.ja.md` §10 に記載している。
そこで意味してはならないのは、そのページがあたかも画面に出ているかのように振る舞うことである:
`ArticleWebView` の `active` パラメータ（ページャの現在位置にあるページだけが `true`）は、
Compose 自身のセマンティクスツリーとは独立に、ネイティブビュー側で直接次の 2 つをゲートする
——ネイティブ `WebView` のアクセシビリティノードとナビゲーションイベントは、どちらもこの
ツリーを完全にバイパスするため——

- **ナビゲーション。** 非アクティブなページの `RequestInterceptor` はあらゆる URL を拒否する。
  これにはライブラリがスクリプト起点の `location.href` やメタリフレッシュを報告してくる場合も
  含む（ライブラリはこれらを実タップと区別しない）。これが無ければ、フィード自身が自動遷移する
  コンテンツや悪意あるコンテンツによって、ユーザーが一度も開いていない記事から外部ブラウザが
  起動されたり、画面外の `WebView` が共有プロファイル上の任意のオリジンへ誘導されたりし得る。
- **アクセシビリティ。** `platform/NativeWebViewAccessibility.kt` の
  `setNativeWebViewImportantForAccessibility` は、非アクティブなページの `WebView` に Android の
  `IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS` を設定し、記事本文が実際に存在するその
  サブツリーごとスクリーンリーダーの線形移動から除外する。周囲の Compose `Box` にも
  `clearAndSetSemantics {}` を付けているが、それだけではネイティブビュー自身のアクセシビリティ
  ノードには届かないため、両方が必要になる。デスクトップの `actual` は no-op ——
  `PaneLayout.Triple` は非アクティブなページを一切マウントしないため。アクティブなページ自身の
  コンテナには代わりに `liveRegion = Polite` による記事タイトルのアナウンスを付けている——
  ページャのユーザースクロールを無効化する（上記）と、その組み込みのページ変更アナウンスも
  一緒に消えるため、スクリーンリーダー利用者が記事間を移動する手段は
  `articleSwipeAccessibilityActions` のカスタムアクションだけになる。

**ネイティブ WebView をそもそも生成できない環境**では、リーダーは記事を Compose で描画する
フォールバックに切り替わる。`platform/NativeWebViewSupport.kt` の `isNativeWebViewSupported()` が
ライブラリのネイティブエントリポイントを 1 回だけプローブする — ライブラリはプラットフォーム／
アーキテクチャの組み合わせごとにビルド済みバイナリを 1 つずつ同梱しており、バイナリが無い
組み合わせでは `UnsatisfiedLinkError` が発生する。これがコンポジションの中から送出されると、
モーダルのエラーダイアログの裏でウインドウが停止する。プローブが失敗した場合、`ArticleWebView` は
`WebView` ではなく `ui/article/ArticleContentView.kt` を描画する。

このフォールバックは、生の記事本文ではなく **WebView に渡されるはずだった完成ドキュメント文字列
そのもの**を受け取り、ksoup で再パースする（`ui/article/ArticleContentParser.kt`）。リーダーの
4 つの状態（プレースホルダー、本文なし、本文ロード中のヘッダのみ、通常の記事）は上記の
ドキュメントビルダーが既に決定しているため、ここで導出し直すとロジックが二重化し、2 つのリーダーが
乖離していくからである。ブロック構造（`<figure>`/`<figcaption>` のグルーピングや `<dl>`/`<dt>`/
`<dd>` の定義リストを含む）・インライン装飾（記事側の `style=""` が持つ色・サイズ・太さも
`ui/article/InlineCss.kt` で解釈し、実際の CSS カスケードと同じくインラインスタイルを優先させる）・
画像（`srcset`／遅延読み込み属性、および画像しか持たない段落やリンクを消えるままにせず実際の
ブロック画像へ昇格させる処理を含む）を再現し、ブラウザエンジンを本当に必要と
する内容（iframe、スクリプト駆動のウィジェット、動画）は外部ブラウザで開くボタンになる。本文全体は
`SelectionContainer` で包まれており、WebView 版のドキュメント本文と同様にテキストを選択・コピー
できる。これはタイトル・インラインリンク（`LinkAnnotation.Clickable` であり、競合する
`Modifier.clickable` ではない）とも共存する。なお移植の
対象はリーダー自身の CSS ではほとんどない。ドキュメントが宣言しているコンテンツ向けルールは 5 つ
だけで、それ以外（段落の余白、見出しサイズ、リストのマーカー、`pre` の等幅、blockquote の
インデント）はブラウザが暗黙に提供しているものであり、Compose 側ではそれを明示的に定義し直す
必要がある——`MaterialTheme.typography` にではなく、**ドキュメント自身**の等幅スケール
（`ui/article/ArticleTextStyles.kt`：UA 既定の見出し比率とブロックマージンを、フォントサイズ設定と
連動するよう `sp` 経由で換算したもの。WebView 側の `font-size: N%` が連動するのと同じ理屈）に
対応付ける。このリーダー自体がブラウザの描画結果を再現しているのであって、アプリ自身の UI クロームを
描いているわけではないためである。ただし一部はあえて UA 既定へ寄せず、アプリ独自の装飾を残している
——引用の縦バー、コードブロックの背景、表の行罫線はいずれもそのまま維持され、表の列幅は固定値では
なく内容から計測される（`ArticleBlockViews.kt` のカスタム `Layout`）。

この経路では AWT のサーフェスを一切生成しないため、上記のヘビーウェイト interop に関する制約は
どれも当てはまらない。ウインドウ全体の再描画は起きず、Compose はペインの上に自由に描画できる。
分岐は `reader` ラムダの内側にあるので、ペイン自体の構造はどちらの経路でも無条件のまま変わらない。
現時点でこれが必要になる具体的なプラットフォームは Linux arm64 である。根拠、
`-Dkeryx.reader.webview` による上書き、そして arm64 Linux バイナリを同梱するバックエンドへの
移行がなぜ大がかりな変更になるのかは `known-issues.ja.md` を参照。

このフォールバックにはブラウザエンジン由来のスクロールが存在しないため、
`ui/home/KeyboardNav.kt` の共通ハンドラーがその `LazyListState` を直接駆動する——↑/↓ は
固定の行分だけ、Space / Page Down（逆方向は Shift+Space / Page Up）はビューポートの
大部分を移動し、Home / End は記事の先頭/末尾へ直接ジャンプする——いずれも通常のブラウザと
同じ挙動である。`ArticleContentView.kt` の
`FallbackReaderScrollHost`（`HomeScreen.kt` で一度だけ提供される `staticCompositionLocalOf`）
が、`ArticleDetailPane`/`ArticleWebViewCarousel`/`reader` ラムダを介したコールバックの
引き回しなしに、このハンドラーから現在アクティブなリーダーインスタンスへ到達する手段になって
いる——`LocalSnackbarHostState` が別の横断的関心事に対してすでに使っているのと同じパターンで
ある。これはネイティブ WebView リーダーには一切影響せず、実際にフォーカスを保持している間は
従来どおり自身でスクロールを処理する。

### デスクトップトレイ（プラットフォーム分岐）

`tray/KeryxTray.kt` が 4 実装のいずれかを選ぶ。

| プラットフォーム | 実装 | 理由 |
| --- | --- | --- |
| macOS | `MacTray`（生の AWT `TrayIcon`） | Compose の `Tray()` は `TrayIcon.setPopupMenu()` を使い、macOS では左右どちらのクリックでもメニューが開いてしまうため。 |
| Linux（SNI ホストあり） | `LinuxTray`（D-Bus StatusNotifierItem） | AWT は X11 で透過トレイアイコンを描画できないため（下記）。 |
| Windows | `WindowsTray`（生の AWT `TrayIcon` + `JPopupMenu`） | `Tray()` のメニューは `java.awt.PopupMenu` であり、JDK の Windows ピアは表示スケール 100% 超でラベルを重ねて描画するため。コンテキストメニューを AWT から移したのと同じ不具合（下記「ネイティブコンテキストメニュー」参照）。 |
| Linux（SNI ホスト無し） | Compose `Tray()` | そのままで問題ない。 |

`MacTray` と `WindowsTray` はどちらも生の `TrayIcon` を駆動して `Tray()` を迂回するが、理由は無関係で
あり、意図的な差異が 2 つある。1 つは、`MacTray` のインボーカ用 Frame は常時表示・フォーカス不可である
（AWT の `PopupMenu` は自前のネイティブなモーダルループを持つため）のに対し、`WindowsTray` のそれは
フォーカス可能で使用時以外は非表示である（`JPopupMenu` は所有ウィンドウがフォーカスを保持し、かつ
失える場合にのみ外側クリックで閉じるため）。もう 1 つは、`MacTray` がイベント自身の
`xOnScreen`／`yOnScreen` からメニュー位置を決めるのに対し、`WindowsTray` は `trayMenuAnchor` を通して
`MouseInfo` を使うこと。`TrayIcon` の MouseEvent は Windows では**デバイスピクセル**、macOS では
**ポイント**を運ぶ一方、`Window.setLocation` はどちらでもユーザー空間を要求するためである。両者とも
`newArticleNotifications` を自分で消費する（キューされた `TrayState` 通知を実際の OS 通知に変えるのは
Compose の `Tray()` だけであるため）。

4 つの実装はいずれも同じ表示判定 `tray/TrayActionPolicy.kt` の `trayWindowShown`（表示中**かつ**
最小化されていない）を使い、表示/非表示ラベルと `main.kt` の唯一のメニュー項目ハンドラを決める。ハンドラは
表示中なら隠し、それ以外は `activationRequests`（最小化解除・前面化・フォーカス）を通す。アイコンの
クリックは、表示中*かつフォーカス中*のときだけ隠し（`shouldHideOnTrayAction`）、それ以外は前面に出す。
どちらの判定も `TrayWindowAction` を返し（表示/非表示の項目は `trayMenuToggleAction`、アイコンのクリックは
`trayIconAction`）、それを実行するのは `main.kt` の `applyTrayWindowAction` だけである。

**Linux で SNI が必要な理由**: `sun.awt.X11.XTrayIconPeer.IconCanvas.paint()` はアイコン描画の *前* に
24x24 のキャンバス全面をコンポーネント背景色で塗り潰し、さらに `sun.awt.X11.XSystemTrayPeer` は
トレイマネージャーの `_NET_SYSTEM_TRAY_VISUAL` を読まないため XEmbed ウィンドウにアルファチャンネルが
存在しない。したがって PNG の中身に関わらず AWT のトレイアイコンは必ず不透明（白）の四角の中に描画される。
SNI ならパネルへ生の ARGB ピクセルを渡せる。

専用のセッションバス接続（`SniConnection`、`withShared(false)`、well-known 名
`org.kde.StatusNotifierItem-<pid>-1`）に 2 つのオブジェクトを export する。

- `/StatusNotifierItem` — `SniStatusNotifierItem`（`org.kde.StatusNotifierItem`）。`IconPixmap` は
  バッジ付きグリフをビッグエンディアン ARGB32（`TrayPixmap.kt`）で複数サイズ提供する。`ItemIsMenu = false`
  にすることで、左クリックがメニューではなく `Activate` に届く。
- `/StatusNotifierItem/menu` — `SniDBusMenu`（`com.canonical.dbusmenu`。アプリ内アップデート項目・
  セパレータ・表示/非表示・終了の順——`tray/TrayMenuModel.kt` の `MENU_UPDATE_ID` /
  `MENU_SEPARATOR_ID` / `MENU_TOGGLE_ID` / `MENU_QUIT_ID` がこの順）。
  ラベル／enabled 変更（アップデート項目自身の `enabled` 切り替えを含む）時は revision を上げつつ、
  変化した項目だけを名指しした
  `ItemsPropertiesUpdated`（`TrayMenuModel.kt` の `changedItemProperties`）を発火する ——
  `LayoutUpdated` ではない。メニューの形（存在する項目）は一切変化せず、かつ一部のクライアント（GNOME Shell の
  AppIndicator 拡張）は `label`／`enabled` を `GetLayout` で自発的に再取得しないため、
  `LayoutUpdated` だけを送ると既に開いたメニューが古いラベルのまま固まってしまう。
  `AboutToShow` は引き続き現在のラベルと `GetLayout` が最後に返した内容を比較するため、
  シグナルが落ちても復旧する。なお GNOME はメニューが開くまでシグナルを退避し、開いた後も初回
  描画をブロックせずに貼り替えるため、変化したラベルは一瞬だけ直前の値が見える。これは既知の
  アーティファクトであり（`known-issues.ja.md` 参照）、こちら側では解消できない。再び
  `LayoutUpdated` に手を出す理由にはならない。

アイコンのアセットも同じ分岐に従う。透過が効いて 22px 以上で合成される 2 経路は outlined
（`tray_icon_outlined.png`）、Windows の通知領域と Linux の AWT フォールバックはフルカラー
（`tray_icon.png`）。後者はアイコンが小さく、ティントもされず、不透明な箱の上に描かれるため。

どちらの export オブジェクトも接続を保持せず、シグナル発火はコールバックとして注入するため、バス無しで
単体テストできる。デスクトップ通知は同じ接続上の `org.freedesktop.Notifications`（`LinuxNotifier`）で
AWT のバルーンを置き換える。その `image-data` ヒントは SNI ピクスマップのビッグエンディアン ARGB32 とは
異なり **RGBA** である点に注意。

検出は `main.kt` の `application {}` より前に行う（セッションバスが無応答でも起動が止まらないよう
タイムアウト付き）。セッションバスや `StatusNotifierWatcher` が無ければ `null` となり、AWT
フォールバックが選ばれる。起動 *後* にウォッチャーが現れた場合は再起動まで AWT 経路のままだが、
一度確立した後のウォッチャー再起動は `NameOwnerChanged` で復帰する。

これら一式は `expect`/`actual` ではなく `desktopMain` に置く。`main.kt` からしか到達せず、ViewModel や
Repository は触れず、Linux のパネルプロトコルにモバイル側の対応物が無いため。

### ネイティブコンテキストメニュー（プラットフォーム分岐）

`platform/NativeMenu.android.kt` の `nativeContextMenu` は、同じ呼び出し箇所（記事行、
フィード／フォルダー／タグ行）を長押しで開く Material 3 `DropdownMenu` で裏打ちする。実装は
自前の `awaitEachGesture` ループで、最初の押下（down）は消費しない。押下が
`viewConfiguration.longPressTimeoutMillis` の間、離されも（up）どこか他所で消費されもせずに
（例えば `LazyColumn` のスクロールに奪われる、など）生き残った場合にのみ長押しと判定する。この
検出ループが意図的に `PointerEventPass.Main`（子孫→祖先）を読むのは、子孫が既にそのジェスチャーを
奪っていないかを観測する必要があるからである。長押しが確定した後の**消費**ループは一転して
`PointerEventPass.Initial`（祖先→子孫）に切り替わる: このノード自身の消費が、他のどのノードよりも
先に届くようになる — 直前でチェーンされている `ui/home/ListRowChrome.kt` の `listRowClickable`
（より外側のノード）にも、行に**埋め込まれた**プレーンな `clickable`（タグ行のカラードットや
フォルダー／タグ行の展開シェブロンなど、子孫にあたる要素 — `Main` だけではこのノードより先に
同じイベントを見て、指を離した際に自分のタップを発火してしまう）にも。`PointerInputChange.isConsumed`
は同じ変化に対して全ノードで共有されるため、`Initial` パスで一度消費すれば十分で、`Main` で
重ねて消費する必要はない。これにより、埋め込みコントロールへの長押しが行のメニューを開くと同時に
そのコントロール自身のタップ動作も発火してしまう、という事態を防いでいる。`NativeSubMenu` は
ネストしたポップアップを開くのではなくその場でドリルダウンする（先頭の「戻る」行がトップレベルを
サブメニュー自身の項目に差し替える）。以下のデスクトップ実装とは異なり、Android には固有の挙動が
2 つある: 長押しが確定しても `onOpen`（デスクトップの「右クリックで行を選択する」フック）は
一切呼ばれない — Android の長押しはメニューを開くだけで、行の選択は行わない。また同じ
`awaitEachGesture` ループは、指が `viewConfiguration.touchSlop` を超えて動いた時点で長押し判定を
打ち切るため、行の上で始まったゆっくりしたドラッグ（`LazyColumn` のスクロール）が長押しと
誤認されることもない。

`platform/NativePopupHandles.desktop.kt` の `defaultPopupHandle` は、同じ呼び出し箇所をデスクトップでは
長押しではなく右クリックで開き、2 つの実装のどちらかで裏打ちする。

| プラットフォーム | 実装 | 理由 |
| --- | --- | --- |
| macOS | `AwtPopupHandle`（`java.awt.PopupMenu`） | AWT が本物の `NSMenu` に写像し、かつ AppKit はポイント基準なので、モディファイアが算出する Dp 空間の座標をデバイスピクセルへ変換する必要がない。 |
| Windows / Linux | `SwingPopupHandle`（`javax.swing.JPopupMenu`） | Linux では AWT の `PopupMenu` が Swing の Look & Feel を無視する heavyweight な XAWT ウィジェットで、Motif 世代の見た目のままになるため。Windows では JDK の AWT メニューピアが Java のユーザー空間とデバイスピクセルの変換を一切行わず、メニューが `ウィンドウ原点 + クリックオフセット ÷ スケール` に開き、行の高さがそこに描かれる文字の `1 / スケール` にしかならず、表示スケーリングが 100% を超えるとラベルが重なるため。 |

`defaultPopupHandle` の `macOs` 引数（既定値はプロセス定数）は、`NativeMenuTest` がどの CI ホストでも
対応関係を固定できるようにするためだけのものである。アプリではなく選択されたバックエンドに追随して
変わる挙動が 2 つある。セパレータが Swing 経路では `JPopupMenu.Separator`、AWT 経路では `"-"` ラベルの
`MenuItem` になること、そして修飾キーなしのショートカット（F2 / Delete）がアクセラレータ列に表示される
のは Swing 経路だけであること（`java.awt.MenuShortcut` は常にプラットフォームの主修飾キーを含んでしまい、
構造的に表現できない）。`forceHeavyweight`（`isLightWeightPopupEnabled = false`）は Swing のポップアップが
記事リーダーの WebView の背後に描画されるのを防ぐためのもので、Linux では FlatLaf があるので冗長だが、
`installLookAndFeel` のシステム L&F 分岐を通る Windows では必須である。

### ネイティブファイルダイアログ（プラットフォーム分岐）

`platform/FilePicker.desktop.kt` の `defaultFilePickerBackend` は 2 つの実装のどちらかを選ぶ。
`NativePopupHandles.desktop.kt` の `defaultPopupHandle` と同じ Linux は Swing・他は AWT という分岐だが、
ファイルダイアログは Windows を AWT 側に残す点だけが異なる。Windows の `java.awt.FileDialog` は本物の
`GetOpenFileName` パネルであり、メニューピアのようなスケーリングの問題が無いためである。

| プラットフォーム | 実装 | 理由 |
| --- | --- | --- |
| macOS / Windows | `AwtFilePickerBackend`（`java.awt.FileDialog`） | AWT が実際のネイティブパネル（`NSSavePanel` / `GetOpenFileName`）に写像し、ネイティブの上書き確認も含めて提供する。 |
| Linux | `SwingFilePickerBackend`（`javax.swing.JFileChooser`） | `sun.awt.X11.XToolkit.createFileDialog()` は `GtkFileDialogPeer` を選ぶが、そのネイティブ GTK コールバックは、記事リーダーの WebView がプロセス内で WebKitGTK を 2 つ目の GTK コンシューマにした状態だと NULL の `JNU_GetEnv` の返り値を逆参照し、JVM をクラッシュさせる SIGSEGV になる。`JFileChooser` はどの Look & Feel でも純粋な Swing であり（FlatLaf の初期化に失敗した際のシステム L&F フォールバックも含む——`GTKLookAndFeel` 自身の `GTKFileChooserUI` もまた純粋な Swing であるため）、そのネイティブコードには一切到達せず、アプリの他の Linux Swing 画面と同じく FlatLaf にも追従する。 |

ダイアログの親ウィンドウは呼び出し元から渡すのではなく、デスクトップ版 `actual` の**内部**で解決する
（`KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow`、表示中の `Frame` へのフォール
バック付き）。`LocalNativeWindow` は常にメインウィンドウにしか解決されず、modeless な設定ウインドウ
から開いたダイアログの親としては不適切なため。`JFileChooser` にはネイティブな上書き確認が無い
（Linux で置き換える前の AWT `FileDialog` は SAVE アクションに無条件で
`gtk_file_chooser_set_do_overwrite_confirmation(dialog, TRUE)` が設定されており、macOS/Windows は
今もネイティブにこれを提供している）ため、`SwingFilePickerBackend` はこれを明示的に
（`resolveSavePath` + `JOptionPane` による確認）復元しており、Linux の従来動作をクラッシュ修正のついでに
静かに退行させることはない。

**将来課題**: 同じ `FilePickerBackend` の継ぎ目に `org.freedesktop.portal.FileChooser`（XDG デスクトップ
ポータル）バックエンドを追加できる。SNI トレイや AppMenu で既に使っている dbus-java 接続経由で、
KDE/GNOME 純正のダイアログ（かつサンドボックスに適合した挙動）が得られる — クラッシュ前の Linux の
`FileDialog` は GTK 経由で既にネイティブの上書き確認を持っていたので、ポータル経由のダイアログも
恐らく同様であり、`SwingFilePickerBackend` の明示的な `resolveSavePath`/`JOptionPane` によるフォール
バックは不要になる見込みである。ポータルバックエンドが無い環境では `JFileChooser` にフォールバック
する。検出は `KeryxTray` が SNI と AWT を選び分けるのと同じく、起動時にセッションバス上の
`org.freedesktop.portal.Desktop` の有無を確認する方式になる。

### アイコンセット

`ui/common/KeryxIcons.kt` が全 UI 呼び出し箇所の唯一の間接参照点になっており（意味的な名前 →
`composeResources/drawable/` 配下のバンドル Android Vector Drawable XML）、`expect`/`actual`
でプラットフォームごとに分割されている — 2つのターゲットが意図的に異なるアイコンセットを
バンドルしているため。デスクトップ側の `actual` は Tabler Icons（MIT）を使用する
（デスクトップ3OS共通で macOS 寄りの見た目に近づけるための選択。詳細は `ui-guidelines` skill）。
Android 側の `actual` は Material Symbols Outlined（Apache-2.0）を使用し
（`androidMain/composeResources/drawable/` にバンドル）、Android 自身のネイティブな
視覚言語に合わせている。`KeryxIcon(...)`（`Icon` のラッパー composable）は引き続き単一の
`commonMain` 定義のままで、`KeryxIcons` オブジェクトが選ぶアイコンだけがプラットフォームごとに
異なる。macOS と iOS/iPadOS の SwiftUI アプリ（`appleApp/`）は Kotlin の `KeryxIcons` とは無関係で、
SF Symbols を直接使う（`Image(systemName:)`、`Label(_:systemImage:)`）。そのため Kotlin 側にそのための
差し替え機構はない。

## ドメインモデルの方針

SQLDelight の生成クラス（`Feeds` / `Articles` / …）をそのまま各層で使う。列名は snake_case のまま
プロパティになる（例: `feed.site_url`）。真偽値・タイムスタンプは `Long`（0/1・Unix ミリ秒）で保持し、
表示時に kotlinx-datetime で変換する。別途ドメインモデルクラスは定義しない。

唯一の例外が `domain/ArticleRepository.kt` の **`ArticleListRow`**（記事一覧が描画する8列:
`id` / `feed_id` / `title` / `url` / `published_at` / `created_at` / `is_read` / `is_starred`）。
モデリングのためではなくコストのために存在する — `Articles` 全体は `content` / `summary` /
`search_text`、つまり記事本文を2重に持つため、一覧で `*` を選ぶと1回の emission が全記事の
テキスト量に比例してしまい、しかもこのクエリは `articles` と `feeds` への書き込みのたびに再実行される。
`articles.sq` の一覧クエリはこの8列だけを射影し `::ArticleListRow` でマップする。本文は選択された
記事について `getArticleById` で読むので、`_selectedArticle` は `Articles` のままである。
この読み込みは UI スレッド外で行い、最後の選択だけを反映する（latest-wins）— `content` を含む行を
JVM ドライバがそのスレッドに割り当てた接続で読むため、マージやリフレッシュの書き込みロック下では
`busy_timeout` を UI スレッドで使い切りうるし、矢印キー長押しなら毎秒30回それが起きる。
`HomeViewModel` は同期的な `selectionCursorId` を併せて保持しており、キーボード操作は
最後に完了した読み込みではなくユーザーの実際の現在位置から進む。
射影を絞ると SQLDelight はクエリごとに別の型を生成するため、この手書きの共通型が
`watchArticles` の5分岐を単一の戻り値型に保っている。パラメータ順は SELECT の列順と位置で
結び付いている（`ArticleRepositoryTest.articleListRowMapsEveryProjectedColumnToItsOwnField` が担保）。

リーダーツールバーの既読/未読ボタンは、本文の読み込み中に遅れる `_selectedArticle` ではなくこのカーソルから
描画する。`HomeViewModel.selectedArticleShownUnread`（と、SwiftUI アプリが選択直後に同期的に読む
`isSelectedArticleShownUnread()`。遷移先のリーダーがまず前の記事の状態を描かないようにするため。flow が値を
届けるたびにも、届いた値（その選択より前のものかもしれない）を使わずにこれを読み直す）は、
カーソルが指す未読記事のときだけ true になる（`isShownUnread`）ので、本文が届くまでは新しい記事に対して
ボタンは「既読」を表示する。ただし、その間に既読/未読の操作が行われていれば、ボタンはそれをすぐ表示する。
その操作は `SelectionReadIntents`（`setRead` と `markAllRead` が書き、本文の適用時にも使われる記録）から読み戻す
（`pendingReadIntent` がその選択以降のものだけを数える）ので、どの経路の操作でも同じように反映される。
トグルも同じ値に結び付いている。`toggleReadSelected` はカーソルの記事を対象に、ボタンの表示と逆の状態へ
設定するので、この間のタップが前の記事に当たることはなく、2 回目のタップは 1 回目を取り消す。

選択に関するそれ以外のものもカーソルに従う。`HomeViewModel` はカーソルから 2 つの値を導出する（どちらも
`DerivedStateFlow` なので、カーソルとずれた値が読まれることはない）。`selectedArticleId`（カーソルそのもの。
記事一覧のハイライトとスクロール、狭いレイアウトの pager の追従、URL コピーの ✓ の照合に使う）と、
`selectedArticleRow`（カーソルの記事が読み込み済みならその記事、そうでなければ選択時の一覧の行に、その間の
楽観的な既読/スター操作を反映したもの。リーダーツールバーのスター・ブラウザーで開く・コピー・共有、
メニューバー、キーボードショートカット、ツールバーのフィード名はこれを対象にする）である。

一覧が選択を見える位置までスクロールするのは、`selectedArticleId` ではなく `selectionRevealRequests` の変化で行う。
これはユーザーが別の記事へ動かした選択（どの経路でも、そのような `selectArticle` 1 回につき 1。すでに選択
している記事をもう一度選んでも数えない）を数える。カーソルは、ユーザーが操作して
いなくても動く（同期マージで選択中の行が表示されなくなる（削除済みでスターなし）と、直前の記事へカーソルが戻る）ので、そのたびに一覧が勝手に
その記事へスクロールし戻ってはならない。フィルタ切り替えによる選択の解除や、復元された選択は要求に含めない
（復元された選択は、最初の composition が自分で見える位置に出す）。検索結果リストも同じ規則に従う。
要求があったときと、結果が最初に届いたときにだけ選択へスクロールし、結果の中身が変わっただけではスクロールしない——
背景の書き込みで検索が再実行されたり、表示されなくなった（削除済みでスターなし）選択が差し戻されたりしても、選択した行まで一覧を引き戻してはならない。クエリを変えるのは、ユーザーが別の一覧を求める操作なので、フィルタを
変えたときと同じく、結果は先頭に戻る（ペインを再マウントしたときは位置を保つ）。
`toggleStarSelected` も `toggleReadSelected` と同じくカーソルの記事を対象にする。本文の読み込み中に切り替えた
スターは記録され（2 つ目の `SelectionReadIntents`）、読み込んだ行に重ねられる。この読み込みは
`dbWriteDispatcher` の FIFO の外で行われるため、書き込み前の行を読むことがあるからである。既読/未読ボタンだけは
引き続き `selectedArticleShownUnread` を唯一の情報源にする。

単体の（pager でない）リーダーは `readerContent`（`None` / `Header(row)` / `Full(article)`）で動く。
通常は前の記事から新しい記事の `Full` へ直接切り替わり、文書の読み込みは 1 回で済む。画面に残しておく読み込み済みの記事がないとき（起動後や
フィルタ切り替え後の最初の選択）は、待たずにすぐ `Header` を出す——ツールバーと一覧のハイライトはすでに新しい
選択を指しているので、「記事が選択されていません」のプレースホルダーを出すと食い違うためである。本文の読み込みが
`READER_HEADER_FIRST_GRACE_MS`（50 ms）以内に戻らなかったとき——同期のマージや FTS の再構築の書き込みロックを
待っているとき——だけ、`hydrateSelection` が起動する猶予タイマーが `Header` を出す。新しい記事の一覧の行から
タイトル・日付・リンクを空の本文の上に表示するもので、pager が本文未読み込みのページに描く文書と同じである。
タイマーは読み込みのどの終わり方でも必ず cancel され、発火時には自分の選択が最新で、カーソルが指していて、
まだ読み込まれていないことを確かめる。ヘッダーは本文が届いたとき、`selectFilter`、記事が表示されなくなったことの検出で
消える。ヘッダー表示中に新しい選択が行われると、リーダーを前に読み込んだ記事へ戻して猶予期間を待つのではなく、
そのままヘッダーを新しい記事のものに切り替える。Compose の単体リーダーと macOS の SwiftUI リーダーがこれを
描画する。iOS の pager は描画しない（本文がまだないページは従来どおりリーダーの背景だけを表示し、その本文が
届く途中の間は読み込みインジケーターのスピナーを重ねる）。本文の読み込みが失敗したとき（ベストエフォート、
[error-design.ja.md](error-design.ja.md) を参照）も `Header` を出すが、`bodyPending` は false になる: 記事を
選び直すまで本文は来ないので、リーダーの読み込みインジケーターはそれを待たずに消える（前述の「リーダーの読み込み
表示」を参照）。失敗の記録は、すべての `selectArticle`（選び直しが読み込みの再試行になる）、本文の到着、
`selectFilter`、行が表示されなくなったことの検出で消える。

**本文がこの端末にない記事。** 記事の行は文章より先に届くことがある（[sync-architecture.ja.md](sync-architecture.ja.md) の
「本文」）。そうした記事を選ぶと、`HomeViewModel.obtainMissingBody` が `OPENED_BODY_FETCH_DELAY_MS` だけ待ってから（J/K で一覧を
送っていく間は何も取得しないため）`SyncRepository.fetchBody` に求める。答えが出るまで、リーダーは `bodyPending` が true の `Header` を表示し、
その後は `showRow` が文章を表示するか、`Header.problem`（`BodyProblem`）が、文章がない理由と次にすることを示す。失敗の後も（この端末自身の障害でも）記事の行を見続ける（`articles` への書き込みのたびと、取得した文章の保存のたび、`SyncRepository.storedBodies`）ので、後の同期が届けた文章も表示する。文言は、
Compose では `ui/i18n/BodyProblemMessages.kt`、SwiftUI では `NotificationMapping.swift` にある。もう選ばれていない記事の結果は、
保存はするが画面には影響せず、pager のページは `ArticleContentCache.arrived` を通して受け取る。取得するのは選択中の記事だけで、pager が用意しておく
前後の記事は取得しない。

### 起動：UI スレッドではデータベースを読まない

データベースを開くときはマイグレーションが走ることがあり、開いたあとでも、別の書き込み（`WorkManager` の更新やマージ）の
後ろで読み取りが待たされることがある。そこで UI は、組み立ての途中でデータベースを開くことも読むこともしない:

- **`presentation/startup/AppStartup`**（Koin single、Compose アプリ）が、3 つの段階を UI スレッドの外で、それぞれ 1 回だけ、
  1 つのロックの下、アプリのスコープで実行する: データベースを開く、`PreferencesController` を作る、Home が復元する内容を読んで
  （`prepareHomeLaunch` → `HomeLaunch`: フィルター・記事・一覧のモード）それから `HomeViewModel` を作る。コンポジションは状態が
  許すまで `ui/startup/StartupGate` で止まるので、その間に再生成された Activity も同じ状態を待つだけでよい。
- **復元する内容は、あとから埋めるのではなく先に読む。** `filterRestoredOnLaunch`・`initialHomePane`・記事一覧の最初の値は
  構築時に決まるので、Home の最初のフレームがそのまま最終形になる。`HomeViewModel` の Koin 定義は引数に `HomeLaunch` を
  要求するため、早すぎる解決は、UI スレッドで黙って読むのではなく例外になる。
- **`HomeViewModel` の構築そのものはメインスレッドで行う。** 構築中にメインスレッドで起動したコルーチンは、後ろのほうで
  初期化されるプロパティを使うので、別のスレッドで構築すると組み立て途中の状態が見えてしまう。読み取りと構築の間に
  コミットされた書き込みは、構築の直後にコミットされたものと同じ仕組みで反映される。
- **最初にクエリを実行した側がファイルを開く。** Android ではそれが `AppStartup` ではなくバックグラウンドの処理のこともある。
  `SQLiteOpenHelper` は 1 つのスレッドだけに開かせて（マイグレーションも行わせ）、ほかは待たせる。`KeryxApplication` は開くだけで、
  Home が復元する内容は UI が求めたときに読む。プロセスがバックグラウンドの処理のためだけに動いていることがあるからである。
  `FeedRefreshWorker` は `AppStartup.openDatabaseAndAwait()` を通して開き、失敗していたオープンもやり直す。そのため UI の
  ないプロセスでも、ワーカーのオープンが成功すれば `awaitDatabase()` を待つ処理（検索索引の補完）が先へ進む。DB が開いた
  時点で戻り、同じロックの下で続く UI 側の段階（Home の準備）は待たない。
- **デスクトップ**はウィンドウができる前にデータベースを開き（`openDatabaseOrExit`）、`main.kt` が `prepareHomeAndAwait()` を
  待つので、ウィンドウに待機画面が出ることはない。
- **Apple アプリ**は同じ段階を、バックグラウンドで実行する 2 つの `suspend` 関数で行う。`KeryxSdk.start` がデータベースを開いて
  オブジェクトグラフを組み立て、続いて `KeryxSdk.prepareHome` が同じ `prepareHomeLaunch` で Home が復元する内容を読む。
  `AppModel` は両方を待ち、`homeViewModel` とすべての observable をメインアクターの 1 回の処理で組み立てるので、組み立て途中の
  モデルはどのビューからも見えない。それより前に届いたものは捨てずに `App/StartupGate.swift` で待たせる: 開かれた `.opml` は
  起動の失敗と再試行をまたいで待ち、バックグラウンド更新は失敗したときまたは実行枠が終わったときに諦める。バックグラウンド
  更新は専用のゲートで `start` だけを待つ。Home を表示しないので、Home が復元する内容の読み込みに実行枠を使ってはならない
  からである。`prepareHome` が失敗したあとの再試行は、起動済みの SDK のまま Home の準備だけをやり直す。`prepareHome` の
  読み込みは SDK のアプリスコープで動くので、`KeryxSdk.close()` はそれを止め、終わるのを待ってからデータベースを閉じる。シーンフェーズ（iOS）とキーウィンドウの状態（macOS）は覚えておき、SDK ができたときに
  反映する。テーマと「最小化で起動」はもっと早く要るので、`local_settings.json` だけから読む
  （`KeryxSdk.savedLocalSettings`）。失敗した起動は、自分の処理を止めてからデータベースを閉じ、このファイルは決して
  書かない。新しいビルドのデータベースを開けない古いビルドが、自分の知らない設定を落としてしまうからである。

### id の振り直し

**レイヤリングの例外: `DatabaseDriverFactory` の actual は `domain/` に依存する。** 各プラットフォームの
`DatabaseDriverFactory` の actual（`data/local/`）は `KERYX_SCHEMA_CALLBACKS` を組み込み、その `TagFolderIdRekey`
（`domain/`）が `IdGenerator` と `IdRemapSql` を使うため、`data/local/` が通常とは逆向きに `domain/` へ届く。
これは意図したもので、そのままにしてある。`IdGenerator` は名前から導かれる id の唯一の出どころで、タグとフォルダーを
作るリポジトリと共有している。移行は、ずれていく恐れのあるコピーではなく、そのコードそのものを呼ばなければならない。
また `TagFolderIdRekey` は、`DatabaseMerger` がダウンロードしたファイルの移行でも実行し、`V2IdentitySql` と多くの
テストも使っている。これと `IdGenerator` / `IdRemapSql` を `data/local/` へ移しても、逆向きになる層が入れ替わるだけで、
広いパッケージ名の変更という代償だけが残る。

タグやフォルダーの id は変わりうる。v2→v3 移行はすべての行を名前由来の id へ振り直し、同期マージは行をその同一性の
正規の id へ移す（`domain/V2IdentitySql.kt`。[sync-architecture.ja.md](sync-architecture.ja.md) の「タグとフォルダーの
同一性」）。フィードと記事の id も変わりうる: 同期マージ、または同じホストへの恒久的なリダイレクトが別のフィードの
URL に着いたフィード更新は、1 つの同一性のフィードをすべてその正規の id へ、その各記事を `(フィード, guid)` のキーの
正規の id へ移す（`domain/FeedIdentitySql.kt`。同「フィードと記事の同一性」）。移動はすべて（kind は `tag`・`folder`・
`feed`・`article`）`domain/IdRemapSql.kt` を通して `ks_id_remap` に記録され、連鎖を畳むので、
旧 id はその行が今持つ id へ 1 回で写る（[db-schema.ja.md](db-schema.ja.md) を参照）。データベースの外でそうした id を
保持しているものはこれに追従するので、振り直しによって選択やユーザーの書き込みが宙に浮くことはない:

- **公開。** `domain/IdRemaps`（Koin の single）は、畳んだ表のうちタグ・フォルダー・フィードの移動を `StateFlow` として
  保持する（`IdRemap`: 種類ごとの旧 → 新。`idRemapPublished` で読む）。`DeltaSync` は、すべてのマージ（受信のものと
  差分同期以前からの移行のもの）のコミット後に、`FeedRepository` はフィード更新のリダイレクトによる統合のコミット後に——
  どちらもその中ではなく——`publishFromDb()` を呼ぶ。失敗はログに残すだけで同期もフィード更新も失敗させない。次の
  マージか起動時に追いつき、どの書き込みも古い id を自分で解決するため。リダイレクトの統合では、生成された文が
  コミット時に、公開より前に一覧へ知らせ、同期マージでも公開より前に別の書き込みが一覧を再実行しうるので、id が
  消えたと判断する保持側は、まずデータベースから対応表に追いつく（後述）。記事の移動は意図的に含めない: フィードの
  統合は統合されたフィードの記事をすべて移し、データベースの外で保持されるものよりはるかに多いので、時間をまたいで
  保持される少数の記事 id は、代わりにデータベースから 1 つずつ解決する（後述の「記事」参照）。
  バッチの流れではなく対応表全体の `StateFlow` にしたのは意図的である: 遅れて収集を始めた保持側もそれまでの振り直しを
  すべて受け取り、置き換えられた値は新しい値に含まれ、同じ値を再適用しても何も変わらない（表は畳んであり、旧 id を
  持つ生きた行はない）ので、取りこぼしも二重適用もない。
- **ローカル設定。** `SettingsRepository` は、公開された値を `lastFilter`（`tag:`・`folder:`・`feed:` のフィルター）、
  `collapsedFolderIds`、`expandedTagIds`、`faviconMissedAt` のフィードのキー（統合された 2 つのフィードがどちらも記録を
  持っていれば早いほうを残す）に適用する。書き換えは読み込んだ表とその後のすべての値で 1 つで、何かが変わったときだけ
  保存する。`lastArticleId` は書き換えない: `HomeViewModel` が復元するときに解決する。
- **`HomeViewModel`。** 公開された値ごとに（`presentation/home/IdRemapping.kt`）、選択中のフィルタと行（`filterSelection`、
  `_selectedRowInstance`。フォルダーや振り直されたタグの下に入れ子になったフィード行も含む）を新しい id へ移す——`selectFilter` を通さず直接移すので、選択が
  「すべてのフィード」に戻ることはなく、記事・ピン・カーソルもそのまま残る（外部仕様 §9「Least surprise」）——。
  進行中のプルのフィルタも一緒に移す（`HomeRefreshController.remapPulls`。プルはそれぞれのトークンで追うので、
  プルの終わりは今も自分を取り除く）。
  さらに `FeedListExpansion` の折りたたみ/展開の集合を書き換え、保留中の削除フォールバック
  （`DeletedItemFallback.remapPending`）を削除対象が今持つ id へ移す。そのフォールバックは、その id で比較し、忘れる。
  振り直し前にフィードリストが描画した行は古い id のままクリックされうるので、`selectFilter`、フォルダー/タグの
  開閉、`revealFeedListRow` も、受け取った id を現在の値で解決する。フィード id は、選択中の記事のフィード名と
  ファビコン、行ごとの更新スピナー（フィード更新は始めたときの id でフィードを数える）でも追従する。保存済みの
  フィードのフィルターは `feeds.resolveId` を通して復元するので、アプリを閉じている間に行われたマージも、公開された
  対応表が読み込まれる前から生き延びる。移動の前に描画された行から始めたフィード更新も、その id を解決する
  （`FeedRepository.resolveFeedId`）。保持しているタグ・フォルダー・フィードが消えたと判断する前——保留中の削除の
  フォールバック、インラインリネームの行——には、データベースから対応表に追いつく（`catchUpIdRemapFromDb`）。一覧が
  対応表より先に届くことがあるため。
- **記事。** 時間をまたいで保持される記事 id は、公開された対応表ではなく、行を指さなくなった時点でデータベースから
  解決する。`articles` への書き込みのたびに走るピンと選択の照合が、表示される行の無い保持中の id を見つけると、
  まずそのうちどれが移ったかを問い（`articles.movedIdsIn`。`ArticleRepository.movedArticleIds` を通して）、すべての
  保持側を各 id が今持つ id へ移す（`remapHeldArticleIds`）: 既読状態とスター解除のピン、選択、そのカーソル（選択とは
  数えないので一覧はスクロールしない）、保留中の行とヘッダー、既読/スターの意図と書き込みの世代、新着の追跡とその
  表示範囲、保存済みの記事——それが済んでから、残りを削除されたものとみなす。各移動はセッションの間、畳んで保持し、
  その前に始まった操作（本文の読み込み、既読/スターの書き込みの完了や巻き戻し）は、捕まえた id を `currentArticleId`
  で読み替える。これは公開してあり、SwiftUI のリーダーが保存したスクロール位置の記事を選択と比べるのにも使う。選択の
  本文の読み込みと起動時の復元は `articles.getByIdResolved` で行を読むので、マージと競合した読み込みも移った先の記事に
  着く。記事一覧の新着の差分は、候補の id のうち移動が着いたものを `articles.rekeysOnto` に問い、それらをすでに表示して
  いた記事として扱ってまだ見ていない状態を引き継ぐので、統合された記事を新着と数えることはない。
- **「フィードを表示」。** 通知の `ShowFeedDetail` は、通知が出たときにフィードが持っていた id を保つ。
  `HomeViewModel.showFeedDetail`——両 UI が呼ぶ 1 つの実装で、その後それぞれが自分のペインにフォーカスする——は、まず
  データベースから振り直しの対応表に追いつき、それから `selectFilter` でフィードを選ぶので、その後マージがフィードを
  移してまだ公開していなくても、フィードの正規の行に着く。
- **書き込み。** タグ・フォルダー・フィード・記事の id を受け取るリポジトリの書き込みはすべて、書き込み文そのものの
  中で id を解決する（`tags.sq` / `folders.sq` / `feeds.sq` / `feed_fetch_state.sq` / `feed_tags.sq` / `articles.sq`。文の
  一覧は [db-schema.ja.md](db-schema.ja.md) にある）。そのため、マージがその間に移したフィード id のもとで取得したフィード
  更新、開いたままのリネーム欄、
  `SerialWriteQueue` に積まれた項目、振り直し前に始まったドラッグも、移った先の行に適用され、何にも当たらずに
  終わることも外部キー違反（ローカル書き込みの失敗になる）になることもない。解決は文の一部なので、トランザクションの
  最初の書き込みより前の読み取りは増えない。`FolderRepository.reorderFolders` は、新しい並びを計算する前に
  2 つの id も解決する（従来どおりトランザクションの外で）。
- **選択に基づく読み取り。** 記事一覧のタグ・フォルダーのクエリ（`articles.sq` の `watchByTag` / `watchByFolder`）、
  検索の範囲（`FtsSearch` の `articleScopeSql`）、プルが対象とするフィード（`feed_tags.sq` の `watchFeedIdsForTag`、
  `feeds.sq` の `getByFolder`）も同じ方法で id を解決する。マージのコミットは、`publishFromDb()` が選択を移すより
  前に一覧を再実行するので、これが無いと一覧は古い id のもとで一瞬空になり、新着ピルの件数とスクロール位置を
  失う——2 つの処理のどちらが先に走っても。

- **記事一覧はそのまま。** 選択中のフィルタは、ユーザーの選択の世代とともに運ばれる（`presentation/home/HomeListScopes.kt`
  の `FilterSelection`、`HomeViewModel.filterSelection`）: `selectFilter` は新しい世代を始め、振り直しは世代を保つ。
  別の一覧への切り替えに応じる処理はすべて、フィルタの値ではなく世代で判断する——ピルの裏の新着の追跡を作り直すのは
  新しい世代のときだけ（`filteredArticles`）、Compose の `ArticleListPane` が先頭へ戻すのは別のフィルタへの新しい世代の
  ときだけ（自分の世代を保存していたプロセスが復元されたときも切り替えではない）、SwiftUI の一覧の
  `ArticleListTopReset` と macOS の表のリセットは `HomeObservable.filterGeneration` で判断し、iOS のプルの待ちを
  終えるのも新しい世代だけ。そのため、選択中のタグやフォルダーが振り直されても、スクロール位置、ピル、プルの
  表示は保たれる。
- **フィードリストもそのまま。** `HomeViewModel.selectedRowGeneration` はユーザーが行を選んだ回数を数える。フィード
  リストのスクロール追従（Compose の `FeedListPane`、macOS の `FeedListView`）は、振り直しで id が置き換わる
  `selectedRowInstance` ではなく、これで判断する。インラインリネームは、始めたときの id で行を指し続け、行との
  比較は、タグ・フォルダー・フィードの行のどれでも `HomeViewModel.idRemap` を通して行う（Compose の
  `InlineEditTarget.remappedBy` / `resolvedIn`。一覧と表は別の flow で UI に届き、順序は不定）。そこまでに
  入力した文字はペイン側（`InlineEditState`、`SidebarDialogState.renamingDraft`）が持つので、新しい id で作り直された行は
  その続きから始まる。振り直しで composition から外れたエディタはフォーカスを失ったことにならず、何も確定しない。
  タグとフォルダーの名前は `HomeViewModel.tagFolderLabels`——各行の名前とその序数を 1 つにした flow——からだけ描画する
  ので、名前と序数が別々のスナップショットから来ることはない。

Apple アプリは、`HomeViewModel` から読むものと一時的な UI 状態（インラインリネームの行キー、削除確認中の行、
ドラッグ）以外に、タグ・フォルダー・フィードの id を独自に保持しない。一時的な状態からの操作は、上の解決付きの書き込みを
通る。サイドバーは、保持した行キーと行を `SidebarIdRemap`（`HomeViewModel.idRemap` のタグ・フォルダー・フィードの
振り直しを持つ）を通して比べる。独自に持つ唯一の記事 id である iOS のリーダーの保存したスクロール位置は
`HomeViewModel.currentArticleId` を通して選択と比べ、通知の行の「フィードを表示」は `HomeViewModel.showFeedDetail` を呼ぶ。

## ナビゲーション

`ui/navigation/Navigator.kt` は現在の `Screen`（`Setup` または `Home` の一値——スタックではなく、
3番目の `Settings` という値も存在しない）を保持し、`replace()` で切り替える。設定は Home の上に表示される
ダイアログであり、記事ビューは Home 内のペインであって、どちらも独自のルートではない。

### Home の適応的ペインレイアウト

`ui/home/HomePaneLayout.kt` は、Home の3ペイン（フィード一覧・記事一覧・記事詳細）のうち
いくつを横並びで表示するかを、利用可能な幅だけから解決する: `PaneLayout.Triple`（3ペインすべて —
デスクトップは `WINDOW_MIN_WIDTH` が常に `TRIPLE_PANE_MIN_WIDTH` 以上であるため常にここに解決される。
`core/Constants.kt` の当該定数の KDoc 参照）、`PaneLayout.Dual`（記事一覧 + 記事詳細）、
`PaneLayout.Single`（1ペインのみ、スマートフォン幅）のいずれか。どちらの閾値も独立した
ブレークポイントではなくペイン幅の定数から合算しており、とくに `TRIPLE_PANE_MIN_WIDTH` は最小幅では
なくリサイズ可能な2ペインの *既定* 幅から求めている: 3枚すべてを同時に下限へ張り付かせなければ収まらない
程度の幅——Android タブレットの縦向き——は狭いレイアウトとして扱う。これはタッチ環境でとくに効く。
`ResizableDivider` にドラッグのアフォーダンスが無く、ユーザーがペインを広げ直せないためである
（当該定数の KDoc 参照）。`feedListIsDrawer(layout)`
（`layout != Triple`）が、以下のあらゆるレイアウト判断が分岐する唯一の情報源である:
`Triple` 以外のすべてのレイアウトでは、フィード一覧はオンスクリーンのペインではなく Gmail 風の
モーダルナビゲーションドロワー（`ModalNavigationDrawer`）となり、`ArticleListPane` 自身のヘッダー
にあるハンバーガーボタン（`onOpenDrawer`）で開き、中の何かを選択する（`onSelectionAdvance`）と
閉じる。`HomePane.FeedList` という enum の値自体は今も存在する——`Triple` が描画するのはこれ
だからだが、狭いレイアウトで `visiblePanes` がこれを返すことは無く、`NarrowPaneRow` はこの不変
条件を自前の `require()` で強制している。

ナビゲーションスタック自体は常に3段（`HomePane.FeedList` → `ArticleList` → `ArticleDetail`）だが、
狭いレイアウトでは depth 1（フィード一覧）に到達できない——ドロワーは `focusedPane` が指す
スタックの一部ではなく、開いても `focusedPane` は進まないし、`initialPaneFor`/`paneForFeedDetail`
（後述）もそこには決して解決されない。このため、狭いレイアウトでは「今キーボード操作の対象は
フィード一覧か」という問いに `focusedPane` だけでは答えられない（Android タブレットには物理
キーボードが接続されうる）——その答えを必要とするすべての呼び出し箇所（矢印キーのルーティング、
F2/Delete のフィード一覧ショートカット、各ペイン自身の `focused` 引数——選択行のキーボード
フォーカス枠/減光を駆動する）は代わりに `HomePaneLayout.kt` の
**`keyboardPaneFor(focusedPane, feedDrawerOpen)`** を読む。これはただ一つの純関数であり、
ドロワーが開いていれば常に `HomePane.FeedList` に解決し（`feedDrawerOpen =
feedListIsDrawer(paneLayout) && drawerState.isOpen`——開いている間は `focusedPane` に関わらず
常に画面の最前面にあるため）、それ以外では `focusedPane` そのものに解決する。`focusedPane` と
`feedDrawerOpen` を呼び出し箇所ごとに個別に読んでいた頃は、同じドロワー優先の判定をその都度
手で再導出する必要があった上、一度実際にそれが食い違うバグがあった:
`HomeScreen` の `Triple`/ドロワーの `FeedListPane` と `ArticleListPane` はそれぞれ独自に
`focused` フラグを計算しており、両方が同時に `true` になり得た（`PaneLayout.Dual` でドロワーが
開いている場合）ため、2つのペインに同時にキーボードフォーカス枠が描かれてしまっていた——
`keyboardPaneFor` はこれを構造的に不可能にする。すべての消費側が、この関数が解決する
ただ一つの値だけを読むようになったからである。

F2/Delete のフィード一覧ショートカットは、同じファイルの
**`feedListItemKeysActive(keyboardPane, textInputFocused)`** でさらに一段絞り込む: キーが効くのは
`keyboardPane` がフィード一覧で、*かつ* テキスト欄（検索欄、行のインライン編集欄）がフォーカスを
持っていないときだけである。`HomeScreen` はこれが成り立つ間だけ `homeKeyboardShortcuts` に名前変更・
削除のハンドラーを渡し（ハンドラーが `null` ならキーは消費されない）、同じ値を
`MenuController.feedListKeysActive` に反映する。`computeMenuUiState` はそこから
`renameOrDeleteShortcutActive` を導き、アプリケーションメニューのフィード ▸ 名前変更・削除は
そのときだけキー単体のアクセラレータを持つ（それ以外では `AppMenuTree.kt` が項目の `shortcut` を
`null` にし、Swing ではアクセラレータ自体が付かない）。項目自体は行のコンテキストメニューと同じく、
選択があれば常に有効。SwiftUI 版は自前の同等の判定（`HomeCommands.bareKeysActive`）を同じ
`renameOrDeleteShortcutActive` に渡す。

**`focusedPane` 自体が「進む」のは `PaneLayout.Single` のときだけである。**
`HomePane.ordinal + 1` がそのままスタックの現在の深さを兼ねるため、`HomeScreen` は別途深さの
状態を持つ必要がない——`platform/BackHandler`（Android では実際の戻るジェスチャー/ボタンを
横取りし、デスクトップでは no-op）が `homeBackAction(layout, depth, searchBarOpen)`
（後述）の有効/無効に従って1段戻し、記事の選択も同じ軸で前に進める——ただし `visiblePanes` が
depth によって実際に変化するレイアウトでのみ。`ArticleListPane` の `onSelectionAdvance`
（ドロワーの `FeedListPane` 自身の同名の引数も同様——こちらは行選択時にドロワーを閉じるだけでなく
`focusedPane` を必ず `HomePane.ArticleList` へ動かす）は `PaneLayout.Triple` と
`PaneLayout.Dual` のどちらでも no-op である。`visiblePanes` が返すペインはどちらのレイアウトでも
既に画面上に揃っており、それ以上 `focusedPane` を進めても、記事一覧ペインが次のフレームで
`focused = false` を報告するだけで得るものが無いからだ——詳細は `ArticleListPane` 自身の
この引数の KDoc を参照。**この `focusedPane` の状態とは独立に、実際の Compose キーボード
フォーカスが画面全体で存在しうる場所はちょうど2つしかない: `homeKeyboardShortcuts` が付与された
ルート `Box`、そして現在入力中のテキストフィールド（サイドバーの検索欄、狭いレイアウト自身の
検索欄、あるいはフィード一覧の行のインライン改名欄のいずれか）である。** 一覧の行自体は決して
実フォーカスを持たない（`ListRowChrome.kt` の `listRowClickable` が
`Modifier.focusProperties { canFocus = false }` でこれを無効化している）——行への到達は完全に
このアプリ独自の矢印キー/J・K モデルによるものであり、Tab 順やクリックによるフォーカス移動では
ない。各ペイン自身の `onActivated` は `HomeScreen` の小さなヘルパーを経由し、`focusedPane` への
作用に加えて実フォーカスをルート `Box` へ戻す——これが、どのテキストフィールドにフォーカスが
あっても、行やボタンへのタップでそこからフォーカスを外せる理由である。

`homeBackAction(layout, depth, searchBarOpen)` は、ペインだけを見る純関数 `canNavigateBack(layout,
depth)`（「1段戻っても実際には画面が変わらない」場合に常に `false` を返す — `Triple` では常に。
`Dual` でも常に——`visiblePanes(Dual, *)` はどの深さでも同じ2ペインを返すため——`canNavigateBack`
が無かった頃は、そこでの戻る操作が何も起こさず黙って消費されていた）に、「戻る操作が実際に何を
するか」のもう半分——展開された検索バーが開いているときはペインを1段戻すのではなくそれを閉じる
こと（下記「`ArticleFilter` から独立した検索」参照）——を組み合わせたものであり、記事一覧が
実際に見えている場所（`Single` の depth 2、`Dual` の全深さ）では `canNavigateBack` より
優先される（バーを閉じることは常にそこでの画面を変えるため）。**記事一覧自身の深さで（バーが
閉じている場合に）`canNavigateBack`/`homeBackAction` が `false`/`None` に解決されるのは
見落としではなく意図的である**——`HomeScreen` の `BackHandler` は `None` のとき自身を無効化するため、
そこでの戻る操作はプラットフォームの既定動作（Android ではアプリの終了）へフォールスルーし、
このコードベースが戻り先の無い操作を握りつぶすことはない。

**リーダー → 記事一覧の戻りは、Android では予測型バックである。** `HomeScreen` は 2 つのハンドラを
無条件に compose し、`enabled` を互いに排他にする（どちらもドロワーが開いている間は譲る——ドロワーは
自前で予測型バックを処理する）: `HomeBackAction.CloseSearchBar` には従来の `BackHandler`、
`HomeBackAction.PopPane`（`PaneLayout.Single` のリーダーの深さのみ）には `platform/PredictiveBackHandler`。
ジェスチャーの進行中、`NarrowPaneRow` は記事一覧をリーダーの**背面**に compose する——`PaneLayout.Single`
では固定の `if` ブロック 2 つを `Box` に重ねて（一覧が先、リーダーが後）配置するため、一覧の出現・消滅で
リーダーの composition 同一性は変わらず、WebView のスロットも再生成されない——そして両者を
`Modifier.offset` だけで動かす（リーダーはスワイプ方向へ、一覧は少しずらした位置からパララックスで入る）。
`ui/home/ReaderBackGesture.kt` が純粋な状態機械（`Idle` / `Tracking` / `Settling`）と進捗 → オフセットの
関数を持ち、`ReaderBackController` がそれを動かす: 進捗の Flow が正常終了したら確定（リーダーを出し切って
から `goBack()` を呼ぶ——ペインを戻す処理と戻り先のフラッシュの実装は引き続きこの 1 つ）、
`CancellationException` ならキャンセル（元に戻してから一覧を外す）、進捗が 1 つも来なかった戻る操作
（3 ボタンナビゲーション、Android 14 未満）は従来どおり即座に `goBack()` を呼ぶ。マニフェストの
`enableOnBackInvokedCallback` が Android 13〜15 を有効にする。検索バーを閉じる戻り、ドロワー、
ダイアログ、設定の戻りはそれぞれ従来どおりで、記事一覧自身の深さは引き続きフォールスルーする（`None`）。

ドロワーが存在する以前と異なり、`PaneLayout.Dual` はもはやスタック上をスライドする窓では
**ない**: フィード一覧がペインではなくドロワーになったことで、`visiblePanes(Dual, depth)` は
深さに関わらず常に同じ `[ArticleList, ArticleDetail]` を返す——記事詳細ペインは記事一覧の常設の
隣人であり、Gmail 自身のタブレット閲覧ペインと同じ形で、自身の戻る操作を持たない
（`ArticleDetailPane` の `onNavigateUp` はそこでは `null`。`swipeNavigation` がそれとは独立した
別のシグナルである理由は下記「`ArticleFilter` から独立した検索」参照）。

狭いレイアウトでは、残る2ペインを `ui/home/NarrowPaneRow.kt` がホストする。これが、スタックの
出入りをまたいで各ペインのスクロール位置を保つ仕組みである。`Dual` はどちらのペインも一切
アンマウントしない（`visiblePanes` がそこでは変化しないため）が、`NarrowPaneRow` はそれでも
`visible.forEach` ループではなく各ペインをそれぞれ固定のソース位置から出力する——ループでは
全イテレーションが同じ compose グループキーを共有するため、将来リスト内での位置が変わりうる
ペインが追加された場合、画面から消えていないにもかかわらず破棄・再構築されてしまう（ペインを
追加する場合も、ループのイテレーションではなく必ず専用の `if` として足すこと）。`Single` は
スタックの深さが `ArticleList` と `ArticleDetail` の間で変わるたびに、1つを除く全ペインを実際に
アンマウントするため、そちらは `rememberSaveableStateHolder` が各ペインの `rememberSaveable`
由来の state（実質は `LazyListState`。`rememberLazyListState` がその形で保持している）を保存し、
リスト state の**初期** index/offset として復元する。よってスクロールは一切走らず、
`known-issues.ja.md` が未修正の上流 Compose クラッシュの要因として挙げている `scrollToIndexIfNeeded`
の経路に新たな呼び出しが増えることもない。リーダー → 記事一覧の予測型バック（前述）は一覧を
より早く——ジェスチャー開始時にリーダーの背面に——マウントし、キャンセルで再びアンマウントする。
マウントのたびに同じ復元が行われ、加えて `ArticleListPane` の既存の「選択行を表示範囲に入れる」効果が
走るが、これは最初の測定を待ったうえで、選択行がすでに完全に見えていれば何もしない（リーダーで選択が
復元後の表示範囲の外へ移っていた場合だけスクロールし、これは従来の戻るでも同じだった）。ジェスチャー中の
一覧はタッチ入力を受けないため、そのスクロールがクラッシュに必要なもう一方の条件であるユーザー操作の
スクロールと重なることはない。`ArticleListPane` の `lastFilter` が
`ArticleFilter.encode()` の文字列を保持する `rememberSaveable` なのも同じ理由による: ペインが
アンマウントされている間にフィルタが変わりうる（通知の `ShowFeedDetail`、あるいは閲覧中フィードの
削除）ため、素の `remember` では再マウント時に新しいフィルタで初期化されてしまい、復元された位置が
前のフィルタの一覧を指したまま先頭へのリセットも起きない。

これが、記事リーダーの WebView を無条件にコンポーズし続けること（前述の「記事リーダー（ネイティブ WebView）」参照）が
デスクトップにおいて安全である理由でもある: デスクトップは常に `Triple` にしか解決されないため、
WebView をホストするペインを含む3ペインすべてがアプリのライフタイム全体でマウントされ続ける。
`Dual` も今ではこれを一切アンマウントしない（記事詳細ペインが常に表示される2ペインの一方であるため）。
アンマウントが起きるのは `Single` の depth 2↔3 の遷移だけであり、Android では（重量級 AWT
インターロップの懸念が無いため）問題ない。

狭いレイアウトでは、`initialPaneFor(layout, saved)` は `saved` の値に関わらず常に `ArticleList`
に解決される——保存された値が `HomePane.FeedList` でも同じで、狭いレイアウトにはフィード一覧のペインが
無い（フィード一覧はドロワーになる）ため復元先にならない——一方 `Triple` では `saved` をそのまま返す
（最後に読んでいた記事）。一覧も無く、どうやってそこへたどり着いたか
という文脈も無いまま記事詳細にいきなり着地するのは、スマートフォンのセッションでは使い勝手が
悪いためである。このクランプは、レイアウト後の実際の幅が判明した最初のフレームで一度だけ適用され、
以後は二度と適用されない — 後からのリサイズや回転で、読んでいる最中のユーザーを弾き出しては
ならないため。同じ最初のフレームの副作用として、`shouldAutoOpenFeedDrawer` が真を返す場合——
フィードが1件も無くクラウド連携も未設定の狭いレイアウトで、それを解消するはずの「+」ボタンが
既定で閉じているドロワーの中にある場合——にはフィードドロワーも自動的に開く
（`HomeViewModel.hasAnyFeed()` は、DB への一回きりの問い合わせであり、既に collect 済みの
`feeds` `StateFlow`——`Eagerly` 共有の初期値が「空」と「まだ読み込んでいない」を区別できない——
とは別物である）。

**検索は `ArticleFilter` から独立しており、そのバリアントではない。** `core/ArticleFilter.kt` が
持つのは `All`/`Starred`/`Feed`/`Tag`/`Folder` のみで、`Search` というケースは存在しない。クエリ
（`HomeViewModel.searchQuery`）は、選択中のフィルタを置き換えるのではなく、それを絞り込む。
`HomeViewModel.searchActive`（`searchBarVisible.value && searchQuery.value.isNotEmpty()`）が、記事一覧
が今表示しているのが検索結果（`HomeViewModel.searchResults`。これ自体が現在のフィルタでスコープ
されている——下記 `FtsSearch.articleScopeSql` 参照）かフィルタ自身の一覧（`HomeViewModel.articles`）
かを示す唯一の派生フラグであり、`ArticleListPane` はこれを読んで、どちらを1つの
`ArticleListPaneContent` 呼び出しに渡すかを選ぶ。フィルタが決して置き換えられないため、検索が
終わるときにスナップショットを取ることも復元することも一切不要である。`FeedListPane` の常設欄
（あるいは狭いレイアウトでバーが開いた後の展開欄）へ入力することが唯一の入口である——
入力欄が開いていれば（`PaneLayout.Triple` では常に開いている）`searchActive` はクエリから導かれるため、
タップ・入力欄に乗ったキーボードカーソル・矢印キーによるナビゲーションのどれでも、検索は同じように始まる。

**`HomeViewModel.searchBarVisible` は検索欄が開いているかどうかを表し**、意味を持つのは狭いレイアウトだけである:
`PaneLayout.Triple` では `FeedListPane` 自身のクエリ欄が常設なので、`HomeScreen` 自身の
`LaunchedEffect(layout)` がそこでは常に `true` に保つ。狭いレイアウトに切り替わったときは、同じ effect が
クエリに文字があるときだけ開いたままにし、それ以外は `ArticleListTopBar` の検索アイコン
（`onSearchClick` → `setSearchBarVisible(true)`）と、展開されたバー自身の戻る矢印（`onExitSearch` →
`homeBackAction` の `CloseSearchBar` ケース → `setSearchBarVisible(false)`）で切り替わる。その存在理由は
「クエリにまだ文字が残っている」ことと「バーが今開いている」ことの間のまさにその隙間である: 狭いレイアウトで
バーを閉じるときは、クエリを消さずにフィルタ自身の一覧を再び表示しなければならず、それにより後で検索アイコンを
再度タップしたときに同じ結果が再び表示される——`searchActive` が両方を要求することがそれを実現している。
`HomeViewModel.pendingSearchFocus` は、一発イベントではなく latch された `StateFlow<Boolean>` である:
入力欄へフォーカスを要求する操作は、バーを開くのと同じクリックの中で発生するため、実際に入力欄を持つことに
なるコンポーザブルはまだコンポーズされておらず、購読者のいない `SharedFlow` では要求が黙って失われてしまう。
latch は、フォーカスを得た入力欄が消費する（`consumeSearchFocusRequest()`）まで立ったままで、
`setSearchBarVisible(false)` は消費されなかった要求を落とす。そのため、古い要求が後で無関係な入力欄の
フォーカスを奪うことはない。

**検索自体のスコープは常に「すべてのフィード」ではなく、現在選択中のフィルタである。** クエリが
有効な間に別のフィード/フォルダ/タグを選択すると、即座に**同じ**検索がその範囲に再スコープされる
（`_rawSearchResults` はデバウンスされたクエリと並んで `_filter` も combine する）。「すべての
フィード」に切り替えればすべてを検索する。`FtsSearch.articleScopeSql` は、`ArticleFilter` の
各バリアントに対応する `WHERE` 句フラグメントを、`articles.sq` 自身の `watchAll`/`watchStarred`/
`watchByFeed`/`watchByTag`/`watchByFolder` クエリと一行単位で一致するように構築する——それらの
既存の非対称性（`Starred` と `Feed` は `feeds` に一切 JOIN しないため、購読解除済みフィードの
スター付き記事・自身の記事もそのスコープでは表示される。`All`/`Tag`/`Folder` は JOIN する）も
含めて。このクエリ機構と組み合わさる部分については `sync-architecture.ja.md` の「FTS5 の扱い」と
`db-schema.ja.md` 自身の `articles_fts` 節を参照。

**検索を終えても何も復元されない。** クエリを消す（あるいは狭いレイアウトではバーを閉じる）ことは、
単に `ArticleListPane` の表示内容をフィルタ自身の一覧に戻すだけである——`selectFilter` と
`setSearchQuery` は互いに独立している（フィルタの切り替えはクエリに一切触れず、クエリの変更は
フィルタに一切触れない）。そして `_pinnedReadStates` は、クエリの変更でクリアされるのではなく、
フィルタ自身の一覧とその検索結果との間で意図的に共有される——そのため、検索の中から既読にした
記事は、あたかも普通の一覧から既読にしたかのように、未読のみ表示の下でも引き続き表示され続ける。

したがって `ArticleListPane` は `searchActive` に関わらず1つの連続したコンポーザブルを描画する
——早期 `return` はなく、`PaneLayout.Single` の `NarrowPaneRow` の各ペインのような分岐ごとの
（アン）マウントも無い。`baseListState`/`searchListState`（独立した2つの `LazyListState`）と
`lastFilter` はすべて最上部で無条件に宣言されており、検索の内外を切り替えてもどちらの一覧の
スクロール位置も破棄されない——検索を経て戻ってきたとき、フィルタ自身の一覧はスナップショット・復元の
手順なしで元の位置のままである。

**記事からスワイプで離れてすぐ戻ると、先頭ではなく読んでいた位置に戻る**——リーダーは両隣の記事を
そのまま保持しているので、離れた記事はそのままの状態で残っている。この記憶は前後 1 記事ずつが対象で、
リーダーが画面に出ている間だけ保たれる: 2 記事以上離れてから戻った場合、記事一覧に戻った場合、
スマホ幅とタブレット幅の間で画面を回転させた場合は、いずれもまた先頭から始まる（後で開き直した場合も
同様）。一覧の先頭/末尾を越えてさらにスワイプした場合も本文はわずかに動いてから跳ね返るため、
境界に達したことをジェスチャーが何もしないのではなく体感として伝える。

#### iOS

iOS / iPadOS アプリは SwiftUI アプリなので、この Compose のレイアウトは適用されない。iOS のレイアウトは
後述の「Apple ネイティブアプリ（SwiftUI）」を参照。

### 楽観的な既読/スターピン留め

`HomeViewModel._pinnedReadStates`/`_pinnedUnstarredArticles` は、ユーザーの操作の瞬間に一覧が
その足元で動いてしまうのを防ぐ仕組みである: 未読記事を選択すると DB への既読反映は非同期
（`dbWriteDispatcher`）で行われるが、行は**今すぐ**既読として表示されなければならず、かつ
未読のみ表示では次のフィルタ切り替えまで一覧から単純に消えてもいけない。`articles` の combine
は、ピンが存在すればそこから各行の `is_read`/`is_starred` を解決し、無ければ生クエリの値に
フォールバックする。

既読状態ピンは、どちらの向きでも**確定した値**を保持する（**既読ピン**または**未読ピン**）: 「未読にする」
（`setRead(read = false)`）はピンを削除せず、未読の値で上書きする。その書き込みが反映されるまで
生クエリはまだ「既読」を返すため、ピンが無ければ未読のみ表示の一覧は行を残す理由を失う。すると
`pagerArticles` を順に巡るリーダーのページャが選択記事 1 件に縮退して保持している全ページを
作り直し、開いている記事が目に見えて再読み込みされてしまう。スターのピンも同様である
（`setStarred`）。

未読のみ表示では、既読ピンを持つ行はピンに含まれていること自体を「今は表示すべき程度に未読」として
扱って残し、未読ピンを持つ行は自身の解決後の `is_read == 0` によって表示される。未読ピンは既読ピンと
違い、生クエリがまだ返している行を補正するだけで、クエリから外れた行（たとえば Starred 閲覧中に
他の場所でスターを外された記事）を再追加することはない。選択中の記事にとってこれは、意図した挙動として、
すでにフィルタのクエリから外れている（それまでは既読ピンで画面に残っていた）選択中の記事が、未読に
すると一覧から外れ、リーダーは表示を続けることを意味する。

したがってこれらのピンは、意図的に DB を先回りしうる楽観的キャッシュである
— しかし、ピンを立てる操作自体は「その後 DB が実際に追いついたか」を再確認しないため、
再検証なしでは、外部からの変更（他端末の同期による「未読にする」・再スター、またはスターなしの記事の
削除）を、書き込みが in-flight の短い間だけでなく**永久に**隠し続けてしまいかねない。

`HomeViewModel.reconcilePinnedArticlesAndSelection` はこの隙間を埋める: `articleChangeSignal` コレクタ経由で
`articles` への書き込みのたびに走り、ピン留め済みの全 ID — および現在の選択のキャッシュされた
フラグ — を `ArticleRepository.aliveArticleFlags` に対する1クエリでまとめて再検証し、記事が
既に存在しないか、フラグがピンの値と一致しなくなったものを外す（選択については更新する）。
選択中の記事（新しい選択が本文を読み込み中ならカーソル側の記事）自身の既読状態ピンも同様に、
記事が生きている間は外さずに現在値へ更新する。これにより、
ユーザーが未読に戻したばかりの記事が外部で既読にされても、開いている記事が未読のみ表示の一覧
（とリーダーのページャ）から外れることはない。
reconcile のフラグ読み取りをあえて `dbWriteDispatcher` — 各ピン設定箇所（`selectArticle`/`toggleRead`/
`toggleStar`/`markAllRead`）が自身の DB 書き込みを投入するのと同じ直列
（`limitedParallelism(1)`）ディスパッチャ — 経由で行っている。そして、これらの各箇所はいずれも
ピン/選択の状態を更新する**前**に、その書き込みを投入している（後にではない）。ピン/選択の
フィールドは `MutableStateFlow` なので、ここであるピンを観測できたということは（flow の
メモリ可視性保証により）そのピンを正当化した書き込みが既に `dbWriteDispatcher` に投入済みで
あることを意味する。同じ FIFO ディスパッチャ経由でこの読み取りを行うことで、その書き込みの
**後**に必ず実行されることが保証され、この関数がまだ in-flight の楽観的書き込みを外部変更と
誤認してまだ正しいピンを外してしまう、という事態が構造的に起こらなくなる。これは実際のマルチ
スレッド・ディスパッチャ（`Dispatchers.Default`）下でのみ意味を持つ懸念であり、既存の単一
スケジューラのテストスイートでは直接再現できない — この不変条件はコードレビューと各呼び出し
箇所のコメントによって担保されており、専用の競合テストによるものではない。

reconcile は、スナップショット後に追加・差し替えられたピンを判定しない（identity で比較する）。
そのフラグは、そうしたピンを正当化する書き込みがキューに積まれる前に読まれているため、そのピンに
ついて判断する材料を持たない。これにより、既読・未読・既読と素早く操作した際に、最新のピンが
まだ反映されていない DB の値で外されることはない。

**書き込みが失敗した場合**（[error-design.ja.md](error-design.ja.md) の「ローカル書き込みの失敗」参照）は、
例外を投げずに通知し、`revertFailedArticleWrite` が楽観的な状態を元に戻す。まず `dbWriteDispatcher` 経由で
——それまでにキューに積まれた書き込みの後ろで——記事のフラグを読み直す。そのうえで、その書き込みが変えたフラグに
ついて、各記事の既読状態ピンとスター解除ピン、選択（`_selectedArticle`、`_pendingSelectedRow`）、既読/スターの
intent（新しく記録し直すので、本文を読み込み中の選択は DB の値を行に重ねる）を DB の値にする。ピンは外さずに新しい
インスタンスへ置き換えるので、ピンだけで表示されている行が未読のみ表示や Starred の一覧から消えることはない。
生きていない記事はピンを外す（reconcile と同じ）。検索結果を表示中なら検索をやり直す。これらはすべて、その種類の
最新の書き込みがまだ失敗したものである記事にだけ適用する（`ArticleWriteGenerations`。フラグごとに 1 つあり、既読・
スターの書き込みのたびに更新される）。その後ユーザーが同じ記事を操作していれば、その新しい操作に任せる。
元に戻す処理は、呼び出し元がピンを立て終えるまで待つ（`ArticleWrite.register`）ので、戻す対象の状態より先に走る
ことはない。読み直し自体が失敗したときは、その書き込みが立てたピン（同じインスタンスのまま残っているもの）だけを
外し、残りは次の `articles` の変更で reconcile が合わせる。

同一フィルタの選び直しは、両方のピン・選択・カーソルをすべてそのまま残す（上記の
`selectFilter` の早期 return）。記事一覧は、常に画面上のペインである（`Triple`/`Dual`）か、
リーダーで読んでいる間を除き narrow レイアウトが画面上に保ち続ける唯一のペインである
（`Single`）かのどちらかなので、現在のフィルタを選び直しても、最初から始めるべき一覧に入ることにはならない。
一方、実際のフィルタ変更はそこに至るどの経路でも変わらず `_selectedArticle` を両方のピンと
一緒にクリアする。これはピンそのものにとって本質的に重要である——選択を残したままだと、次に
ユーザーが「未読のみ」を再度 ON にした瞬間に `HomeViewModel.retrimPinnedReadStates`
がそこから既読状態ピンを再シードしてしまい、このリセット自体が意味を失ってしまう。

`retrimPinnedReadStates()` は `_pinnedReadStates` を、未読のエントリと選択中の記事（それが
既読の場合のみ）だけに刈り込み直す。未読のエントリはメンバーシップによって行を画面に残すことはないが、
その「未読にする」の書き込みがまだ反映されていないかもしれず、捨てると書き込みが反映されるまで未読のみ
表示の一覧からその行が消えてしまう。選択中の記事のピンは 1 回の `update` の中で、更新対象の map に
対して決めるので、再トリムは並行する reconcile と合成される。その間に reconcile が外したピンは
外れたままにし、既存のピンはそのまま残す。reconcile はピンの後で選択記事を更新するため、既存の
ピンを選択記事から作り直すことはしない。選択中の記事がまだ表示されるか（同期マージで削除されて
いないか。スター付きの記事は削除されても表示される——[db-schema.ja.md](db-schema.ja.md) の `articles` 参照）は、
その後で、呼び出し元の（main）スレッドではなく `dbWriteDispatcher` 上の読み取りで
確認する。そのため、マージが書き込みロックを持っていても UI が止まらない。表示されなくなっていた
場合は、そのピンが再トリムで残したピンそのものである場合に限って外す。

これを呼び出す箇所はどれも、既読状態ピンに削るだけの価値がある
エントリが溜まっていることが見込まれる瞬間である——「未読のみ」を ON にした瞬間（`setUnreadOnly`）、
リフレッシュの前後（`HomeRefreshController`。サイクルの開始前と、取得段が終わった時点。後に続く同期の後では
ないので、その同期の最中に読んだ記事のピンは残る）と手動同期の前後（`ManualSync.runs` の各イベント。設定画面から
始めた同期も含む）、そして表示メニューの
明示的な「既読記事を非表示」コマンド（`HomeViewModel.hideRead`）——最後の 1 つだけがユーザーが直接引き金を引く
呼び出し箇所で、「未読のみ」自体からは抜けずに、厳密な未読のみからずれてしまった一覧をその状態へ
引き戻すためのものである。`hideRead` は `canHideRead`（`unreadOnly`・現在画面に出ている一覧——検索中
なら検索結果、そうでなければそのフィルタ自身の一覧で、`pagerArticles` と同じ解決方法——・選択状態を
組み合わせた `StateFlow`）でゲートされているため、選択中の記事以外に既読の行が画面に残っていない状態では
この操作は何もしない。

**記事一覧のモード。** `HomeViewModel.mode` は `ArticleListMode`（`All` / `Unread` / `Starred`、
`presentation/home/ArticleListMode.kt`）で、2 つの独立したトグルではなく 3 つから 1 つを選ぶ形である——理由は
`external-spec.ja.md` §7 を参照。これは 3 つの状態から導かれる：保存される `_unreadOnly`（`lastUnreadOnly`）と
`_unreadOnlyStarred`（`lastUnreadOnlyStarred`、Starred フィルタの下でだけ読む）、そしてセッション中のみで
保存されない `_starredMode`。`selectFilter` は、`ArticleFilter.Starred` を含むすべてのフィルタの切り替えで
`_starredMode` を維持する。Starred フィルタの間は `starredModeEnabled` が false で `articleListModeFor` が
それを無視し、`setMode(All/Unread)` もそれを変えないので、そのフィルタを出ると入ったときのモードに戻る。スター付きモードも未読のみと同じく、フィルタの生クエリ結果（と検索結果）をメモリ上で
絞り込む——`articles` の combine が `is_starred` で絞り込み、未読のみが既読ピンで行を残すのと同じように、
スターを外したピンで行を残す——ので、モードを変えても一覧のクエリは再実行されない。`setStarred` は Starred
フィルタかスター付きモードが適用されているときにスターを外した記事をピン留めし、`setMode(Starred)` はそれ以前の
ピンを捨て、スター付きモードと Starred フィルタでの `markAllRead` は、検索と同じ ID リストの経路で表示中の行だけを既読にする
（Starred フィルタには、スターを外した直後の記事がまだ表示されていることがあり、そのフィルタ自身のクエリでは
届かないため）。リストはフィルタやモードの切り替えに非同期で追いつくので、`markAllRead` は表示中の行が現在の
フィルタとモードのもの（`ListScope`）になってから処理し、それまでに選択がさらに変わった場合は何もしない。
両 UI のツールバーのモードメニュー、表示メニュー（`computeMenuUiState` の `listMode` / `starredModeEnabled`）の
どの経路も、その ⌘/Ctrl+1〜3 のショートカットも含めて `setMode` を呼ぶ。これらのメニューでどの項目にチェックを
付けるかも、1 つの共通ルール `listModeChecked` で決める：現在のモードと、Starred フィルタの下での Starred
（そこではチェック付きで無効——後述）。メニューバーは `MenuUiState.starredModeChecked`
としてこれを読み、両 UI のツールバーのメニューは直接呼ぶ。

`external-spec.ja.md` §7 の要約以外に、ユーザーから見えるモードの挙動:

- 現在のモードをもう一度選んでも何も変わらない。ポップアップボタンは、一覧を絞り込んでいるモードのときは
  塗りつぶす。Windows・Linux と Compose 版の macOS ビルドでは、ポップアップボタンのメニューにも同じ
  ⌘/Ctrl+1〜3 のキーを表示する。iOS / iPadOS ではツールバーにモード名を出す余地がないため、ボタンは
  フィルタアイコンだけを表示する（モードで絞り込んでいる間は塗りつぶす）。フィルタアイコンはそれだけでメニューと
  分かる。iOS ではどのバージョンでも、このボタンを末尾側のまとまりの先頭（全既読の前）に置く。表示の
  オプションであり、iPhone では先頭側に戻るボタンがあるためである。`.navigation` の項目にはしない。この配置は
  左右をシステムが決め、iOS 26 では先頭側、iOS 27 では末尾側に置かれた。macOS はモード名を表示し、ボタンを
  列の先頭側に置く。
- 購読一覧の「スター付き」項目を選んでいる間はスター付きモードを選べない。その項目はもともとスター付き記事
  だけを表示し、購読を解除したフィードのスター付き記事が残る唯一の場所だからである。その項目を選んでも
  スター付きモードは解除されず、フィード・フォルダー・タグ・すべてのフィードに戻ると、スター付きのまま
  表示される。この間「スター付き」は **チェックを付けたまま無効** で表示し、スター付き記事の中での切り替えと
  して選べる「すべて」/「未読」のチェックと並ぶ。ツールバーのボタンには、その「すべて」/「未読」を表示する。
  3 つのうち 2 つに同時にチェックが付くのはここだけで、排他であることへの意図的な例外である。スター付き記事
  だけを表示している場所で、そのメニューの「スター付き」にチェックがないと、スター付きが効いていないように
  読めてしまうため。
- スター付きモード中（または「スター付き」項目の中）でスターを外した記事は、選択かモードが変わるまで一覧に
  残り、「すべて既読にする」は表示中の記事だけを既読にする。
- スター付きモードで一覧が空のときはその旨を表示し、すべての記事を表示し直すボタンを置く。

### 更新の表示と引っ張って更新

要約は `external-spec.ja.md` §9 にあり、更新の種類ごとにどのフィードバックを出すかは同節の「更新のフィードバック」で
決めている。

**引っ張って更新** は、Android では**すべての**幅（大型タブレットが到達する 3 ペインレイアウトも含む）で、
また iOS / iPadOS ネイティブアプリでも有効で、各プラットフォーム自身のインジケーターを使う（Android は
Material 3 の Pull to refresh、iOS はシステム標準の更新コントロール）。デスクトップには引っ張る操作がない。
「すべて更新」と違い、引っ張って更新する場合は、いま画面に出ている一覧の元になっているフィードだけを更新する:

| フィード一覧で選択中の項目 | 引っ張って更新する対象 |
| --- | --- |
| すべてのフィード / スター付き | 全フィード（スター付きの記事はどのフィードにも属しうるため） |
| フィード | そのフィードだけ |
| フォルダー | そのフォルダーに入っているフィード |
| タグ | そのタグが付いているフィード |

- 選択中の項目が購読中のフィードを一つも含まない場合（中身のないフォルダーやタグ）は、取得も同期もせずに
  すぐ終わる。一覧が空でも引っ張れるが、検索結果の表示中——検索結果の一覧を引っ張るのは、その裏にある
  フィードの更新を求める操作ではない——と、フィードが一件もないときは無効になる。
- 「すべて更新」と同じく、クラウドに接続していれば更新のあとに同期が続くが、インジケーターはフィードの更新が
  終わるまでしか表示しない。その同期の進み具合は同期ボタンのスピナーで示す。iOS では、引っ張りがしきい値を
  超えた瞬間にシステムが更新を始めるため、インジケーターを最低約 1 秒は表示する。
- 更新や同期がすでに動いている間に引っ張った場合は新たには何も始めない。フィードの更新中なら、その更新が
  終わるまでインジケーターを表示し続け、同期だけが動いているならすぐに消す。動いているのが自動更新なら、
  引っ張る操作はその更新に相乗りするので、iOS では後述のステータスにその結果が表示される。起動時の処理
  （先に同期し、そのあとに更新する）の同期中に引っ張って相乗りした場合は、その処理の更新が終わるまで
  インジケーターが残る。引っ張る操作に答えるのはその更新だからである。インジケーターの表示中にフィード一覧で別の項目を選ぶと、新たに
  選んだ一覧にはインジケーターを表示しない（更新そのものは続く）。
- Android では、同じ更新を一覧の TalkBack カスタムアクション（「この一覧を更新」）と、記事一覧が画面に
  出ているときの物理キーボードの Ctrl+Shift+R からも実行できる（スマートフォン幅でリーダーだけを表示して
  いるときや、フィード一覧のドロワーが一覧を覆っているときは効かない）。デスクトップでは同じキーはフィード ▸
  更新で、選択中のフィードだけを更新する。これはプラットフォームごとに別の操作であり、1 つの操作への 2 つの
  経路ではない。iOS ネイティブアプリには、この範囲を絞った更新へのジェスチャー以外の経路はなく、iPad の物理
  キーボードでは代わりに「フィード」メニューの「すべて更新」（⌘R）と「更新」（⌘⇧R、選択中のフィードだけ）を
  使える——これらも別の操作である。
- iOS ではサイドバーも引き下げられ、この操作は「すべて更新」になる: 何を選択していても全フィードを更新し、
  クラウドに接続していれば同期が続き、インジケーターは更新が終わるまで（同期の完了は待たずに）表示される。フィードが一件もない
  ときは無効。iOS のナビゲーションバーの「すべて更新」ボタンの代わりで、Mail のメールボックス一覧と同じ
  更新のしかたである。Android のフィード一覧ドロワー（記事一覧に重なるモーダルな面で、ヘッダーに更新ボタンを
  持つ）と macOS のサイドバー（ツールバーのボタンを使う）には引っ張る操作がない。

**iOS の更新状況表示。** iOS では、ユーザーが始めた更新をツールバーのステータス領域（下部バーの中央。Mail が
「メールを確認中…」と表示する場所）に、サイドバーと記事一覧の両方で表示する:

- 実行中に別の更新を始めた場合（引っ張る操作の最中のフィードごとの更新など）は 1 回の確認として扱い、最後の
  更新が終わるまでスピナーを出し続け、結果の件数はすべてを合算する。自動更新の実行中に引っ張るか「すべて更新」を
  実行した場合はその更新に相乗りし、自分が始めた場合と同じようにその結果を出す。同期だけが動いている間や、
  ユーザー自身が始めた更新がすでに動いている間に実行した場合は、それ自体の結果は追加しない。
- 件数は今回取得したフィードの分で、同期で他の端末から入ってきた記事は数えない。
- 同期だけの処理（同期ボタンや、記事を読んだあとの自動同期）はここに出さない: 同期ボタンのアイコンが回る
  ことで示す。待機中は何も表示せず（最終更新時刻も出さない）、バーの分の領域を一覧に回す。
- アプリ自身が引っ張りインジケーターを出して表示することはない（一覧が勝手に引き下がるため）。表示が変わって
  も VoiceOver に読み上げさせることはしない。

**フィードごとの更新スピナー。** 更新の対象になった各フィードは、更新が始まった時点（取得の順番待ちの間も
含む）から、そのフィードの新着記事が反映されるまでスピナーを表示する。スピナーは終わったフィードから順に消え、
消えると同時に未読数が更新される（`FeedRepository.refreshingFeedIds`。[background-update.ja.md](background-update.ja.md)
参照）。スピナーはアイコン自身の枠の中に収まり、未読数とエラー表示もそのまま残る。折りたたまれたフォルダは、
配下のフィードが更新中の間スピナーを表示する。展開中のフォルダ・タグ・すべてのフィード・スターには表示しない
（更新全体はツールバーの更新スピナーが示す）。

## Apple ネイティブアプリ（SwiftUI）

macOS 版と iOS/iPadOS 版は、ロジックを `:shared` で共有するネイティブ SwiftUI アプリである
（`external-spec.ja.md` §2）。この節は、共有 Kotlin コードとこれらのドキュメントが前提とする決定事項を
まとめたもの。

### 配布と共存

- **macOS でユーザーに配布するのは SwiftUI アプリのみ。** GitHub Release の macOS 向けアセット
  （`Keryx-<version>-macos-arm64.{dmg,zip}`、`release.yml` の `package-macos` ジョブ）は SwiftUI アプリである。
  Compose Multiplatform の macOS ビルドはもうリリースせず、手元と CI での確認用としてのみリポジトリに残す。
  Windows・Linux・Android は引き続き Compose アプリを使う。
- **インストール済みの Compose 版 macOS アプリは、自身のアプリ内アップデートで SwiftUI アプリへ移る。** 同じ `.zip` を
  取得し（アセット名は変わっておらず、バンドルは Compose 版の更新機構の検査を通る——
  [background-update.ja.md](background-update.ja.md) の「アプリ内アップデート」参照）、SwiftUI アプリへ自分自身を置き換える。
  以降は Sparkle で更新する。データは元の場所に残り、引き継がれない（下記「両者はデータを共有しない」参照）。
- SwiftUI アプリは **Mac App Store と Developer ID**（GitHub Releases + Sparkle）の**両方**で配布する。両ビルドとも Sparkle の例外を除いて同じエンタイトルメントで
  サンドボックス化し、コードパスを 1 本にする。Developer ID ビルドには Sparkle を加えるが、App Store ビルドには含めてはならない
  （ガイドライン 2.4.5(vii)）。リンクはターゲット単位で決まり、ビルド構成では Sparkle を外せないので、App Store ビルドは
  独立したターゲット `KeryxMacAppStore` とする（定義の共有方法は下記「`appleApp/` の Xcode プロジェクト」参照）。
  - **Sparkle の現在の位置づけ。** `Keryx` ターゲットの macOS ビルドにのみリンクする（`project.yml` の package 依存は macOS に
    絞ってあり、iOS ビルドからは見えず、`KeryxMacAppStore` は依存を宣言しない）。同ターゲットはソースから `Update/` を除外し、
    コンパイル条件 `MAC_APP_STORE` が updater の呼び出し箇所を取り除くので、App Store ビルドに下記の 2 つの操作は無い。
    `Update/AppUpdater.swift` が包み、アプリが持つ 2 つの操作に使う：アプリメニューの
    「アップデートを確認…」と、一般タブの自動確認トグル（設定そのものは `LocalSettings` ではなく Sparkle 自身の
    `UserDefaults` に置く）。`AppModel` は SDK の外で保持するので、起動失敗画面でもメニュー項目が使える——新しいビルドが
    すでにマイグレーションした DB は、更新すれば解決するため。
    `SPUUpdater` は自前で作り、ユーザードライバーは Sparkle の標準のものを 1 つのメッセージだけ差し替える：ユーザーが始めた
    確認でフィードを読めなかったとき（リリース公開後、macOS ジョブが `appcast.xml` を添付するまでの間の 404、またはオフライン）に、
    Sparkle の汎用のエラーではなく、何が起きたかとすべきこと（`UpdateCheckFailure`）を示す。定期的な確認は失敗しても何も表示しない
    ——Sparkle は、確認が動いていることをユーザーが知っているときだけエラーを報告するため。
  - **有効なのは Release ビルドのみ。** `Config/Shared.xcconfig` は `SPARKLE_PUBLIC_ED_KEY`（Info.plist の
    `SUPublicEDKey`）を Release 構成にだけ設定する。これが空の間（Debug ビルド。`Local.xcconfig` で設定した場合を除く）は
    updater を開始しないので、アプリは更新確認のリクエストを一切出さず、2 つの操作はどちらも無効になる。フィードは最新の
    GitHub Release の `appcast.xml` アセット（`SUFeedURL`）。
  - **サンドボックス。** Developer ID ビルドは `Keryx-macOS.entitlements` で署名する——iOS 用ファイルに、サンドボックス下の Sparkle が
    インストーラーへ到達するための mach-lookup 例外を足したもの（Info.plist の `SUEnableInstallerLauncherService`）。App Store
    ビルドには例外が必要な Sparkle が無いので、iOS 用ファイルそのもので署名する。2 つの
    ファイルに共通する項目は揃えておくこと。Developer ID ビルドは実行時検索パスも `Contents/Frameworks` に設定している。既定値は
    iOS にしか合わず、そのままだと「Library not loaded: Sparkle.framework」で起動に失敗する。
- **Mac App Store ビルドと Developer ID ビルドは、システムから見て同じアプリである。** Bundle ID（`works.merc.keryx`。
  App Store Connect で iOS と macOS を 1 つのアプリレコードにまとめるためにも必要）が同じなので、DB を含むサンドボックスの
  コンテナも共有する。macOS 14 以降、システムはコード署名の designated requirement によってアプリをコンテナへ入れるが、
  Xcode は App Store 版と Developer ID 版を互いに受け入れ合う designated requirement で署名するので、どちらのビルドも
  確認なしでそのコンテナを開ける。そのため Developer ID ビルドが DB を新しいスキーマへマイグレーションすると、審査待ちで
  古いままの App Store ビルドは、追いつくまでその DB を開けない（`DatabaseTooNewException`）。ローカルの Apple Development
  ビルドは designated requirement が異なるので、macOS はコンテナへ入れる前に確認を求め、起動時にそれを拒否するとそのビルドは
  起動しない。
- **内部用の Compose macOS ビルドと SwiftUI アプリは同時に起動しない。** 両者は Bundle ID（`works.merc.keryx`）と OPML の
  ドキュメントタイプを共有する。一方の起動中に LaunchServices（Finder、`open`）経由でもう一方を起動しても、起動中の
  アプリがアクティブになるだけ。`./gradlew :composeApp:run` は LaunchServices を経由せず SwiftUI アプリを検知できないので、
  同時に起動しないことは強制ではなく運用ルールである。
- **両者はデータを共有しない。** SwiftUI アプリはサンドボックス化されているため、そのコンテナ
  （`~/Library/Containers/works.merc.keryx/Data/...`）は Compose ビルドの `~/Library/Application Support/Keryx` とは
  別のファイルシステム上の場所にあり、両者の間に移行処理は無い——これは埋め忘れではなく意図した決定であり、2 つの
  インストールは今後もずっと独立したままになる（Compose 版 macOS ビルドは、SwiftUI アプリ公開後も内部・開発用として
  残る。上のひとつ上の箇条書きを参照）。それぞれの `PRAGMA user_version` ガード（上記「DatabaseDriverFactory」参照）は、
  同じアプリの異なるビルドどうしがスキーマの新旧で食い違う通常のケース向けであり、アプリをまたいだアクセス向けでは
  ない——どちらのアプリも、もう一方の DB ファイルを開くことは決してないため。
- **SwiftUI アプリは `keryx://` スキームを登録しない。** 使い道が無いため：OAuth はデスクトップ・Android が使うカスタム
  URI リダイレクトではなく、Swift 自身の `ASWebAuthenticationSession` と各プロバイダー自身のコールバックスキームで
  駆動する（下記「`:shared` の Apple ターゲット」参照）。`keryx://` を所有するのは Compose ビルドのみ。
- **どちらのアプリも、同じ Keychain 項目には書き込まない。** 共有すると、一方のアプリが切断した際
  （プロバイダーのリフレッシュトークンも失効させる）に、もう一方の同期が黙って壊れてしまう。しかも
  Compose 版は、SwiftUI 版がこの Bundle ID を持つより前から存在している。両アプリともサービス名は
  `works.merc.keryx`（Compose 側は `data/cloud/KeychainCoordinates.kt` の `KEYCHAIN_SERVICE`）、
  アカウントもプロバイダーごとに同じで、両者を分けているのは名前ではなく入れ物である：SwiftUI 版は
  Compose 版の `security` CLI が読み書きする通常のログイン Keychain ではなく、**Data Protection Keychain**
  （`kSecUseDataProtectionKeychain`。`keychain-access-groups` エンタイトルメントが前提）にすべての項目を
  保存し、これは Compose 版がまったく到達できない別の入れ物になる。したがってこの分離は、SwiftUI 版が
  `KeryxSdk.start` に `useDataProtectionKeychain = true` を渡すことだけに依存している——テスト向けの
  既定値 `false` のままだと、ログイン Keychain 上の Compose 版の項目そのものに書き込んでしまう。
  Compose 版のサービス名は意図的に変えておらず、既存ユーザーのトークンに移行は不要。詳細は
  sync-architecture.ja.md の「トークン保存先」と `data/cloud/KeychainTokenStorage.kt` 自身の doc を
  参照。

### 共有 Kotlin コード

SwiftUI アプリは、共有 Kotlin コードを Kotlin/Native の framework として利用する。UI はプラットフォームごとに持つ。

- **共有するもの**（Kotlin、UI フレームワーク非依存）：core・data・domain・SQLDelight スキーマ、そして画面の背後にある
  *state holder*（フィルタ、選択、記事リスト、未読のみ、既読を隠す、並び順、検索クエリと結果、新着件数、未読数、それらに対する
  すべての操作）。これらは `external-spec.ja.md` の挙動そのものなので、2 回書くと 2 つのアプリの挙動がずれる。
- **UI ごとに持つもの**：ペイン構成とフォーカス（`HomePane`、フォーカス中のペイン、ペイン幅）、キーボードイベントの処理（各 UI は
  自分のキーイベントを共有のショートカット対応表 `presentation/home/HomeShortcuts.kt` に対応付ける）、ウィンドウの復元、すべての描画。
  検索バーの表示状態は、UI が共有状態に設定する入力（クエリの結果を表示するかどうかを決める）であり、UI が所有する状態ではない。SwiftUI では `NavigationSplitView`・`@FocusState`・`@SceneStorage`・標準のウィンドウ復元が
  これらを担い、Compose アプリは独自の実装を持ち続ける。iPhone では、1 列に畳まれたスタックで表示中の列（サイドバー・記事リスト・
  リーダー）を `@SceneStorage` に保持するので、iOS がバックグラウンドでアプリを終了させた後の再起動では最初のフレームから
  その列で開く。リーダーは `HomeViewModel` が選択として復元した記事があるときだけ復元し、なければ記事リストで開く
  （`Home/CompactColumnRestoration.swift`）。`HomeObservable` は復元されたその選択を自身の init で反映するので、
  この確認が行われる最初のフレームの時点で選択はそろっている。復元した状態をいつ使い、いつ取り消すかは
  `Home/HomeRestoration.swift` が決める。App スイッチャーから終了するとシーンの保存内容は破棄されるので、その起動は
  サイドバーから始まる。選択中の記事のリーダーのスクロール位置も同じ方法で保持し（記事 id とスクロール可能な高さに対する割合、
  `Home/ReaderScrollPosition.swift`）、その記事の文書の読み込みが終わった時点で、WebContent からの復旧と同じ復元処理で適用する
  （下記「SwiftUI のリーダーは WebKit のコンテンツプロセスが落ちたら文書を読み込み直す」を参照）。適用するのは選択中の記事自身の
  ページだけで、スワイプ用に準備しておく前後のページには適用せず、ユーザーが別の記事を選ぶかスタックを移動するまでに限る
  （復元された選択が届くことはこの変化に当たらない）。`local_settings` のキーは使わない。ペイン幅は各プラットフォームの入力方法に合わせる。macOS アプリは、デスクトップと同じく、
  境界をドラッグした幅を保存して次回に復元する。iPad アプリは、Android のタッチ向けレイアウトと同じく、毎回既定の幅を求めて何も保存せず、
  各列の最小幅を下回らないように画面へ収めるのは `NavigationSplitView` に任せる。
- Swift 側は、共有 state holder の `StateFlow` を薄い `@Observable` アダプタ経由で購読する。
- **ローカライズ済みテキストは UI 層で解決し、共有コードでは決して解決しない。** 共有コードはメッセージ ID と引数を出力する。
  Compose アプリは Compose Resources で、SwiftUI アプリは同じ `strings.xml` から生成した String Catalog で解決するので、2 つの
  ロケールのソースは 1 つに保たれる。Info.plist の利用目的の説明文（ローカルネットワーク利用の許可ダイアログの文言）も同じファイルから
  `InfoPlist.xcstrings` に生成する——[build.ja.md](build.ja.md) の「Apple アプリ用の String Catalog」を参照。

### `:shared` の Apple ターゲット

`:shared` は `macosArm64`・`iosArm64`・`iosSimulatorArm64` 向けにビルドされ（macOS のリリースと同じく Apple Silicon のみ。
`lifecycle-viewmodel` に `macosX64` 版がないため）、静的な **`KeryxShared` XCFramework** を生成する
（`./gradlew :shared:assembleKeryxSharedReleaseXCFramework`）。ソースセットは手作業で組んでいる（独自の `jvmCommonMain` が
Kotlin のデフォルト階層テンプレートを無効にするため）：`appleMain` → `macosMain`/`iosMain`、テストは `appleTest` → `macosTest`。

Apple の actual はシステムライブラリだけを使う：CommonCrypto（SHA-1/SHA-256）、Security（乱数、Keychain）、zlib（gzip）、
Foundation/POSIX（ファイル）、AppKit/UIKit（URL を開く）、そしてシステムの sqlite3——アプリの DB には SQLDelight の
`NativeSqliteDriver`、専用コネクションが必要な ATTACH マージと転送ファイルには
`platform/RawSqliteConnection.kt`（SQLiter の sqlite3 バインディング）を使う。**SQLite は同梱しない**：trigram トークナイザ付きの
FTS5 は、サポートするすべての OS のシステム SQLite に含まれ（確認した最も古いものは iOS 17.0 の 3.39.5 で、
それより新しい機能は当てにできない）、macOS と iOS シミュレータ上の `appleTest` で
確認している。トークンは Data Protection Keychain に保存する（`data/cloud/KeychainTokenStorage.kt`。初回ロック解除後に
読み取り可能で、平文へのフォールバックはない。サービス・アカウントと、Compose 版の項目と分かれる仕組みは
[sync-architecture.ja.md](sync-architecture.ja.md) の「トークン保存先」を参照。上の「配布と共存」も参照）。Google Drive は、
`AppleBuildConfig.GOOGLE_DRIVE_CLIENT_ID` で Apple 向け（「iOS」タイプ、client secret なし）のクライアントを
設定すれば提供される — 他のプロバイダーと同じ「ID が空なら選択肢を隠す」規約で判定する。Dropbox・OneDrive の
共通 `keryx://oauth2/callback` リダイレクト（このスキーム自体、Apple アプリは登録しない。後述）とは異なり、
そのクライアント自身のクライアント ID を逆順にした
カスタムスキーム（`com.googleusercontent.apps.<id>:/oauth2redirect`）を使う。詳細は
sync-architecture.ja.md の「Apple 版での Google Drive」を参照。アプリ内アップデート（`updateModule`）は
組み込まない：このアプリは App Store または Sparkle が更新する。

どのプロバイダーも、認可 URL とリダイレクト URI の組み立て自体はデスクトップと同じ
（`OAuthConnectFlow` + `CustomUriRedirectTransport`）。ただし Apple アプリはブラウザを開かず、カスタム URI
スキームを OS に登録もしない：`KeryxSdk.start` の `openAuthorization` クロージャが `AuthorizationLauncher`
を渡し、URL をそのまま Swift に手渡す。Swift は `ASWebAuthenticationSession` を開く——このセッションに
必要な `callbackURLScheme` は `domain/schemeOf` が接続フロー自身のリダイレクト URI から導出するので、
Swift 側が各プロバイダーのスキームを別途ハードコードする必要はない。セッションのコールバック URL は、OS が
ルーティングする `keryx://` リダイレクトとまったく同じように `handleOAuthRedirect` に渡す。デスクトップと
Android は影響を受けない（`AuthorizationLauncher` の既定はシステムのブラウザを開く、従来どおりの動作）。

**App Transport Security。** SwiftUI アプリの Info.plist は `NSAppTransportSecurity` →
`NSAllowsArbitraryLoads` を設定する（`appleApp/project.yml`）。フィードの URL は利用者が選ぶもので、
サーバーによっては平文の `http://` しか提供しない。`external-spec.ja.md` §10 は明示された `http://` を
尊重すると定めており、この例外がないと Darwin エンジン（フィード）、favicon の取得、リーダーの
`WKWebView`（画像・埋め込み）がいずれも `-1022` で失敗する。`NSAllowsArbitraryLoadsInWebContent` は
あえて**併記しない**：iOS 10 以降／macOS 10.12 以降では、このキーが存在すると OS が
`NSAllowsArbitraryLoads` を無視するため。このキーには App Review で理由の説明が必要で、審査メモは
`distribution/app-store/` に置く。Keryx 自身の通信（クラウド同期・OAuth）は、コード上は HTTPS のみのまま。

### `appleApp/` の Xcode プロジェクト

`appleApp/` は SwiftUI アプリを収め、`composeApp/`/`androidApp/` と並んで置かれている。`.xcodeproj` は
コミットしない——**XcodeGen** が `appleApp/project.yml` から生成する（`xcodegen generate`）。これは
SQLDelight・Compose Resources がリポジトリの他の場所で自分のソースファイルからコードを生成するのと
同じ考え方である。`Keryx` の 1 ターゲットで iOS と Developer ID の macOS ビルドをカバーし
（`supportedDestinations: [macOS, iOS]`）、同期を保つべき別の iOS ターゲットは存在しない。
`KeryxMacAppStore` は同じ macOS アプリから Sparkle を除いたものである（上記「配布と共存」参照）。どちらも `project.yml` の
ターゲットテンプレート `KeryxApp` から作り、自分だけのものを足す。そのため `[sdk=macosx*]` のエンタイトルメント指定のように
App Store ビルドへ渡ってはならない設定は、テンプレートに置かない。どちらも共有拡張 `KeryxShare`（iOS と macOS。下の「Keryx へ送られたリンク」参照）を
組み込む。

```text
appleApp/
  project.yml                 XcodeGen の信頼できる唯一の情報源
  Scripts/                    build-shared.sh（アプリと拡張のビルド前処理: XCFramework と文字列カタログ）、verify-store-requirements.sh
  Config/                     Shared.xcconfig（Git 管理外の ../Local.xcconfig を取り込む）
  Keryx/
    App/                      KeryxApp、AppModel（KeryxSdk を持つ）、StartupGate、起動中と起動失敗の画面
    Bridge/                   StateFlow -> @Observable のアダプター
    Home/                     フィード一覧・記事一覧・リーダー
    Settings/, Setup/         設定のタブ、初回セットアップ
    Platform/                 L()/LF() による文字列の取得、OAuth セッション、バックグラウンド更新、バッジ、VoiceOver
    Update/                   Sparkle によるアップデート（macOS）
    Resources/                アセット、アプリアイコン、PrivacyInfo.xcprivacy
  KeryxShare/                 共有拡張: ShareViewController（ShareExtensionSdk の上でアプリの「フィードを追加」シートを表示）と、そのエンタイトルメントと PrivacyInfo.xcprivacy
  KeryxTests/                 Swift Testing。単独（non-hosted）のバンドル
```

- **`:shared` の取り込み**：`project.yml` の `dependencies:` が、あらかじめビルドした
  `KeryxShared.xcframework` をアプリと共有拡張にリンクする（`embed: false, link: true`——静的フレームワークには実行時に
  埋め込むものが無いため、これが適切）。これは XcodeGen 本来のフレームワーク依存の仕組みであり、
  `FRAMEWORK_SEARCH_PATHS`/`OTHER_LDFLAGS -framework`（`.framework` バンドル単体しか解決できず、
  `.xcframework` のプラットフォームごとのスライスは解決できない）でも、Kotlin/Native の
  `embedAndSignAppleFrameworkForXcode` 便利タスク（*動的*フレームワークを単一プラットフォームの
  ターゲットへライブ埋め込みするためのものであり、このリポジトリの `supportedDestinations` でまとめた
  マルチプラットフォームターゲットに対してはそもそも解決できない）でもない。`prebuildScripts` の1項目
  （`Scripts/build-shared.sh`）がビルドのたびに `:shared:assembleKeryxSharedReleaseXCFramework` と
  `:composeApp:generateStringCatalog` を実行するので、Xcode プロジェクトは常に最新の Kotlin ソースを
  リンクする——**常に Release 版の XCFramework** を使う。Swift アプリを Xcode の Debug 構成でビルドして
  も同様で、`project.yml` に別の Debug 用スライスは配線していない。
- **署名とエンタイトルメント**：`Keryx/Keryx.entitlements` は `app-sandbox`・`network.client`・
  `files.user-selected.read-write`・`keychain-access-groups`（`$(AppIdentifierPrefix)works.merc.keryx`。
  Data Protection Keychain のアクセスグループ。上の「配布と共存」参照）を宣言する。iOS と
  `KeryxMacAppStore` はこのファイルで署名し、`Keryx` ターゲットの macOS ビルドは代わりに
  `Keryx/Keryx-macOS.entitlements` で署名する。**サンドボックスの
  エンタイトルメントは、実在する証明書とチームでしか署名できない**——Apple Development（ローカルビルド）・
  Apple Distribution（App Store ビルド）・Developer ID Application（Developer ID ビルド）のいずれかで、
  アドホック署名（`CODE_SIGN_IDENTITY=-`）は `CODE_SIGN_STYLE=Manual` にしても失敗する
  （「requires a provisioning profile」）ので、チームが無い状態で実行可能なエンタイトルメント付きビルドを
  作る方法は無い。`Config/Shared.xcconfig` がアドホック・チーム無しの既定値を設定したうえで、Git 管理外の
  `Local.xcconfig`（見本は `Local.xcconfig.example`）を `#include?` するので、開発者自身のチームは
  コミット済みの設定に触れずにきれいに上書きできる。CI にはチームが無いため、代わりに
  `CODE_SIGNING_ALLOWED=NO` でビルドする——これはコンパイルとリンクは行うがコード署名は一切行わないので、
  ビルドが通ることだけを確認し、実行可能なサンドボックスアプリまでは確認しない（`docs/testing.ja.md`
  参照）。
- **Keryx へ送られたリンク。** `KeryxShare`（`works.merc.keryx.share`。`com.apple.share-services` の拡張）は、
  共有された Web の URL か、無ければ共有テキストを受け取り、URL を取り出して（`extractSharedFeedUrl`。アプリが Android の
  共有に使うものと同じ）、アプリの `Home/AddFeedSheet.swift` を表示し（`Bridge/AddFeedObservable.swift`、
  `Home/NotificationMapping.swift`、`Home/KotlinSendableBridging.swift` も使う）、表示と同時にプレビューする。
  `KeryxShared` をリンクするが、アプリの仕組みは何も起動しない。`sdk/ShareExtensionSdk.kt` が、`domain/AddFeedPreviewer` と
  `FeedFetcher.fetchForPreview`（アプリの `AddFeedPreviewResolver` が処理を委ねるプレビュー）の上に `AddFeedController` を作り、
  Koin もデータベースも同期も使わない（シミュレーター上の Debug ビルドで約 65 MB。iOS の共有拡張の上限は約 120 MB）。
  確定すると、選んだ URL を、それをプレビューしたアドレスとともに Swift に渡し（`onConfirmed`。アドレスは、購読を始めた時点の
  状態から `AddFeedController` の `beforeSubscribe` が渡す。スキームなしで入力されたものには `https://` を付ける。アプリが開くのは
  http(s) のリンクだけのため。そのあと `submit()` は成功を返す）、Swift がそれをそのアドレスと
  ともに *確定済みの購読* として App Group コンテナ（`group.works.merc.keryx`。アプリと拡張の両方が持つ）の受信箱に置く。
  プレビューに失敗したときは、「Keryx に送る」が URL を *リンク* として置く。どちらの場合も、そのあと Darwin 通知
  `group.works.merc.keryx.sharedLinks` を送る（サンドボックス内のプロセスが送れるのは App Group の名前で始まる通知だけ）。
  受信箱は `Keryx/Platform/SharedLinkInbox.swift` である。共有 1 回につき 1 ファイルを
  隠し名で書いてから `Inbox/` へ rename する。アプリはファイルを `Claimed/` へ rename して取得するので、読んでいる間に
  書かれた共有は丸ごと取得されるか次回の取得に残り、失われることも二重に取得されることもない。表示するのは
  最新のもので、それより古いものも一緒に処理する。最新かどうかは、時計（戻されることがある）ではなく、各共有がコンテナ内の
  排他的な `flock` のもとで受け取る連番で決める。取得したファイル名を
  アプリの `UserDefaults` に処理済みとして記録するのは、Home の `AddFeedRequestPresenter` がリンクを受け取ったときだけなので、
  アプリが終了する前に取得したものは次回また取得される。処理済みのファイルの削除に失敗しても二度と表示せず、削除は次の
  取得のときにやり直す。処理済みの最大の連番は印として残す（コンテナの `SharedLinks/delivered-sequence`。連番のファイルを
  失った共有はこれより後の番号を取る。アプリの `UserDefaults` にも写しを置く）。それ以下の共有——新しい共有が処理済みに
  なる前に読み取りに失敗した古い共有など——は、新しい共有の後に表示せず、取得したその場で削除する。処理済みのファイルを
  削除するのは、コンテナの印がそれを覆ってからである。リンクを含まない共有（`extractSharedFeedUrl` が何も見つけない）は、取得したその場で削除し、
  リンクを含む共有を置き換えることもない。拡張も、`http(s)://` を含まないテキストはその旨を表示して受け取らない。
  アプリが取得するのは前面に出たとき（iOS は `scenePhase == .active`、macOS は
  `didBecomeActiveNotification`）だけで、バックグラウンドでの起動では取得しない。`feed:`/`feeds:` リンクは `onOpenURL` に
  届く（`KeryxApp` テンプレートの `CFBundleURLTypes`）。どちらも 1 つの受け渡し口 `App/AddFeedLinkDelivery.swift` を通る
  （土台の `App/DeliveryAfterStart.swift` が、アプリの起動を待って最新の値を 1 回だけ渡す）。新しいリンクが古いものを
  置き換えるが、同じ前面の期間（`AppModel.leftFront` で数える）に取得した共有は、届いた順によらず `feed:` リンクを置き換えない。フィードを指さない `feed:` リンク（`feedSchemeUrl` が何も見つけない）は受け渡し口に入る前に捨てるので、共有を脇へ退けることはない。「フィードを追加」シートはサイドバーではなく `HomeView` に付けて
  あり、コンパクト幅でリーダーを表示中でも開ける。どの経路も `SidebarDialogState.openAddFeed` で開き、Compose の
  `HomeScreen` と同じく、URL なしで開くときは入力中の内容を残し、リンクを渡すときは作り直す。

  確定済みの購読（`Entry.subscribe`）は、リンクとしては表示しない。`claimLatest` は、処理済みの印やリンクの有無で
  捨てる判定よりも前に、これを飛ばす。`App/SharedSubscriptionApplier.swift` がそれらをすべて取得し（`claimSubscriptions`。
  連番の順）、1 件ずつ `KeryxSdk.subscribeSharedFeeds`（`domain/SharedSubscriptions.kt`。「フォルダーなし」の末尾に順番どおり、
  タグなし、新着記事の確認済み処理なし）で購読する。動くのは、アプリが前面に出たとき（`takeSharedLinks` と並んで。
  `takeSharedLinks` はこれを待たない）、Darwin 通知を受けたとき（`Platform/SharedLinkInboxObserver.swift`。macOS では裏に
  いても届き、iOS では起動中だけ）、セットアップが終わったとき、iOS のバックグラウンド更新の前で、どれも SDK の起動
  （バックグラウンドの起動では Home が動かないので `sdkStartup`）とセットアップの完了を待ってからである。同時に走るのは
  1 つだけで、処理中に呼ばれたら、終わったあともう一度走る。なので同じ項目を同時に二重に購読しない。購読できた項目は
  捨てる（`markApplied`。処理済みとして記録して削除するが、処理済みの印は上げない。上げると、セットアップを待っている
  古いリンクを捨ててしまう）。失敗した項目は、バックグラウンド更新のとき（と、iOS でアプリが前面にいないときに
  Darwin 通知で始めた実行）以外は、新しい連番でリンクとして書き戻してから
  捨て、アプリが前面にいれば `takeSharedLinks` をもう一度呼んで、その場でシートを開く（元の連番は、新しいリンクが処理済みに
  なると印以下になり、捨てられてしまう）。それらの実行や、購読が取り消されたときは、次の機会まで残す。
  書き戻すのは、表示を待つリンクがないとき（受信箱の `hasWaitingLink`、シートへ向かう途中の
  `AddFeedLinkDelivery.holdsUntakenLink`）だけである。表示するのは最新のリンクだけなので、書き戻すとそれを置き換えてしまう。
  リンクが待っていれば、その項目も残して次の機会にもう一度試す。そのため、複数が失敗しても、シートを開くのは一度に 1 件である。
  購読してから捨てるまでの間にアプリが終了すると、同じ項目をもう一度反映する。そのため、購読したフィードごとに印
  （`sync_state` の `shared_subscribed:<項目>|<URL>`）を、購読と同じトランザクションの最初に書く
  （`FeedRepository.subscribeFeedTracked` の `appliedMarker`）。印のある URL は飛ばすので、その間にこの端末や同期で
  購読を解除したフィードは、解除されたまま残る。受信箱にもう無い項目の印は、実行のたびに最初に消す
  （`KeryxSdk.forgetSharedSubscriptionsExcept`）。

  拡張は、それを組み込むアプリより先にビルドされるので、アプリと同じく自分のビルド前処理で `build-shared.sh` を動かす。
  拡張は、ネットワーククライアントのエンタイトルメント（macOS のサンドボックス）、アプリと同じ ATS のキー、
  `KeryxShared` の空き容量の確認のためのプライバシーマニフェストの DiskSpace（`E174.1`）を持つ。後の 2 つは
  `verify-store-requirements.sh` が確かめる。拡張の署名には専用の Profile が要る（`docs/build.ja.md` 参照）。
- **About の置き場所。** macOS はアプリメニューの About ウィンドウ（`App/AboutView.swift`）で表示する。iOS には
  そのメニューがないので、設定に About の行（`Settings/AboutSettingsPage.swift`）を置く——バージョンと、Web サイト・
  プロジェクトページ・連絡先・利用規約・プライバシーポリシー・ライセンスへのリンク（App Review はアプリ内から
  辿れることを求める。ガイドライン 5.1.1(i)）。どちらも `App/AboutLinks.swift` の 1 つのリンク一覧を読む。
  `SettingsNavigation.Tab` ではなく iOS の `SettingsView` 内に閉じたページにしてある：通知がここへ誘導することは
  なく、macOS のタブバーには About タブがないため。
- **SwiftUI のリーダーはページ自身を遷移させない。** `Home/ReaderNavigationGate.swift` が `WKWebView` の
  遷移をすべて判定する：文書自身の読み込みと iframe 自身の遷移（script 型の SNS 埋め込み）はその場で読み込む。
  iframe の遷移は宛先の URL を問わない。ページ全体を置き換えるクリック（記事内のリンク、スクリプトが作った
  リンク、`target="_top"`、`target="_blank"`）は `openInBrowserIfAllowed` で外部ブラウザに渡す（http/https のみ）。クリックを伴わない
  最上位の遷移（`location`、meta refresh）は、記事のリンクへの遷移であってもキャンセルする。スクリプトが
  合成したクリック（`a.click()` や dispatch された `click` イベント）は、WebKit が人のクリックと同じ
  `.linkActivated` として報告しても、クリックとはみなさない。そうしないと、フィード本文や埋め込みのスクリプトが、
  記事を表示しただけで（スワイプ用に先読みされただけでも）任意のページを外部で開いたり、別のアプリを起動したり
  できてしまう。`ArticleWebView` は独自の content world で全フレームにユーザースクリプトを入れる。1 つは信頼されて
  いない（`isTrusted` でない）イベントによるリンクの起動を取り消し、もう 1 つはユーザー自身の（信頼された）
  クリックと、リンクのコンテキストメニューが開かれたこと（その「リンクを開く」のため）を、その経路にある WebKit が
  辿るリンク（リンク内の SVG の `<image>` や `<use>` のようなリソース参照は、それを囲むリンクとみなす）とともに
  報告する。iOS では、長押しでメニューを開いたリンクを WebKit 自身も知らせる（`WKUIDelegate` の
  `contextMenuWillPresentForElement`）。closed な shadow root 内のリンクはページからは見えないためである。ゲートがクリックを開くのは、そうしたクリックから 1 秒以内（行き先は問わない。行き先はページ自身の
  クリックハンドラが決められ、スクリプトも同じことができるので、リンクを照合しても動くリンクを拒むだけになる）か、
  そのリンクのコンテキストメニューから 30 秒以内だけで、報告 1 つにつき 1 回だけ、報告した文書の中だけである（リーダーは
  別の文書を読み込むときにそれを捨て、その読み込み中は報告を受け付けない）。JavaScript は有効のままで、残るものは known-issues.ja.md の
  「フィード本文のスクリプトが記事リーダー内で実行される」を参照。これでアプリがアプリ内ブラウザにならず、Apple の
  年齢制限の質問票で「無制限の Web アクセス」とみなされない。Compose のリーダーにはメインフレームの規則を適用しない。
  WebKit は別の最上位の遷移が始まると（ゲートが拒否する遷移でも）進行中の文書の読み込みを止めるので、リーダーは
  自分の読み込みをコミットまで追跡し、それまでに最上位の遷移を拒否したとき、または読み込みが失敗したときに、
  文書 1 つにつき決まった回数まで文書を読み直す（`:shared` の `presentation/article/ReaderDocumentLoad.kt`）。
  これがないと、一覧は新しい選択を示しているのに、前の記事が表示されたまま残っていた。
- **SwiftUI のリーダーは WebKit のコンテンツプロセスが落ちたら文書を読み込み直す。** iOS はアプリが
  バックグラウンドにある間（リンクから開いた外部ブラウザが前面にある間など）に `WKWebView` の WebContent
  プロセスを終了させることがあり、そのままではリーダーが白紙になる。`ArticleWebView` の
  `webViewWebContentProcessDidTerminate` が保持している HTML を読み込み直し、ユーザーがいた位置までスクロールして
  戻す。ページはスクロール位置をスクロール可能な高さに対する割合として、上記のクリック用スクリプトと同じコンテンツワールドに
  登録したメッセージハンドラへ送る（ページ自身のスクリプトからは送れない）。読み込み直した文書の読み込みが終わると、
  リーダーは最後の割合までスクロールし、内容が伸びる間（画像の到着など）数秒間それを適用し直す。ユーザーがスクロール・
  タップ・キー入力をした時点ですぐにやめる（`:shared` の `presentation/article/ReaderScrollRestoration.kt`。
  Compose のリーダーと同じ規則で、iOS と macOS で共通）。VoiceOver の動作中は、ページ内での VoiceOver 自身の
  スクロールをリーダーのものと区別できないので、位置は 1 回だけ適用し、内容が伸びても適用し直さない。
  `Home/ReaderProcessRecovery.swift` はこの再読み込みを文書1つにつき1度だけ許す：
  再びプロセスが落ちたら（読み込み直した文書の commit の前でも後でも。WebContent を落とすページでもループしない）、
  リーダーはそこで諦めて白紙のままにする。新しい再読み込みの機会が得られるのは、別の文書に替わったときと、
  アプリが再びアクティブになったときで、諦めた文書はそのアクティブ化の時点でもう一度読み込まれる：よくある
  終了はバックグラウンドで起き、1度きりの再読み込みもそこで一緒に落ちることがあるので、ユーザーが戻ってきた
  ときにリーダーが白紙のままであってはならないため。この読み込みでも最後の位置に戻る。
- **iOS のリーダーのスワイプページャーは page スタイルの `TabView` ではなく `UIPageViewController` である。**
  `Home/ReaderPageController.swift` がこれを包み、スワイプのたびに表示中のページの前後の記事を id で引く
  （`ReaderPagerPages.id(before:)` / `id(after:)`）。保持するのは表示中のページとその両隣だけ
  （`retainedIds(around:)`。1 つ隣へ行って戻ってもスクロール位置が残るのはこのため）。リーダーの表示中も
  ページ集合は絶えず変わる——`pagerArticles` の最初の発行で 1 ページのフォールバックが一覧全体に置き換わるときや、
  開いている間に反映される更新・同期のたびに——が、page スタイルの `TabView` は項目数と現在のページの対応を
  ゆるくしか保たない：v0.26.0 では、記事一覧へ戻るインタラクティブな pop の間に強制されたレイアウトで、
  コレクションビューが項目の末尾より先のページへスクロールしようとして `NSInternalInconsistencyException` で
  落ちた。前後を id で引けば、ずれる件数そのものがない。
- **`KeryxTests` は単体で完結する（アプリに寄生しない）Swift Testing バンドル**——`dependencies:
  [{target: Keryx}]`/`TEST_HOST` を宣言していない。`supportedDestinations: [macOS, iOS]` のターゲットに
  寄生するテストバンドルには、実在する XcodeGen/Xcode のバグがある：アクティブな destination が macOS
  であっても `TEST_HOST` のパス計算は iOS 流のフラットな `Keryx.app/Keryx` レイアウトを使ってしまい、
  macOS の実際のバンドルは実行ファイルを `Keryx.app/Contents/MacOS/Keryx` の下にネストするため、テスト
  バンドルがホストを見つけられない。アプリに寄生しないということは、`KeryxTests` が `AppModel`/`HomeView`
  を直接検証できないということでもある。代わりに、ロジックだけの Swift ファイルを `appleApp/project.yml` の
  テストターゲット自身の `sources:` に列挙し、アプリに寄生せずに検証する——たとえば `Bridge/` や `Home/` 配下の
  ファイル（`Home/FeedListSelectionEquality.swift` など）。
- iOS シミュレータは arm64 スライスのみを出荷する（`project.yml` の
  `EXCLUDED_ARCHS[sdk=iphonesimulator*]: x86_64`）。リポジトリの他の部分と同じ Apple Silicon 専用の
  方針に合わせている。

### サイドバー（macOS）

サイドバーは標準のソースリストである。`.sidebar` スタイルの `List(selection:)` を使い、フォルダーとタグは
`DisclosureGroup`、行は未読数を `.badge` で出す `Label` にしている。そのため、行の高さ、フォント、アイコンサイズ
（システムの「サイドバーのアイコンサイズ」設定）、選択の形、開閉三角、インデントは、メモアプリや Finder と同じく
すべて `NSOutlineView` が描く（`Home/FeedListView+SourceList.swift`）。標準の選択は、行のキーを介して共有の選択に接続する
（`feedListRowSelection(forKey:in:)`）。←/→ はペイン移動のまま保つため（`external-spec.ja.md` §9）、アウトライン
標準の開閉より先に横取りしている。

グループの区別は、Compose のような区切り線ではなく、Finder やメールと同じくセクションヘッダーで行う。
フォルダーとタグのヘッダーは開閉でき（状態は Apple 版だけの表示状態で、`@AppStorage` に保存する）、
セクション間の余白は固定値で上書きせず、システムのソースリスト既定に任せる。選択中のフィルターの別のコピーに
付けるエコー（Compose では SECONDARY の薄い塗り）は、塗らずにタイトルを `Color.accentColor` にする（アイコンは
ソースリストがもともとアクセント色にしている）。選択とドロップ先はシステムの色のままにする。

ドラッグ＆ドロップは、Compose と同じ共有ルール
（`presentation/home/FeedListDrag.kt` の `resolveFeedListDropHighlight`/`resolveFeedListDropAction`）を適用する。
macOS では、ドロップの行き先を決めて適用するのは `SidebarDropGuard`（位置の読み取りは
`Home/FeedListDropPresentation.swift`）で、フィードバックは Finder と同じく `NSOutlineView` 自身のものを使う。

- **ドラッグは `List` 自身の行ドラッグ用フックである `.itemProvider` で開始する。** クリックとドラッグの判定は、
  行全体で `List` が行う。SwiftUI のジェスチャー方式のドラッグ元は、これらの行では使えない。`.onDrag`/`.draggable`
  は行の内容が描かれている部分でマウスダウンを取るため、アイコンや名前をクリックしても選択されない。`Button` の行は
  ドラッグそのものを奪う。
- プロバイダーのクロージャはドラッグ開始時に実行され、すべてのドロップ先はそのドラッグ中の項目を基に検証する。
  ペイロードは項目の種類ごとに専用のエクスポート型（`works.merc.keryx.app.feedlistitem.feed` と
  `works.merc.keryx.app.feedlistitem.folder`。`project.yml` の `UTExportedTypeDeclarations` で宣言）を使うため、他アプリからのテキストのドラッグが並べ替えと誤認されることはない。
- **フィードとフォルダーのドロップは、すべて SwiftUI ではなく `SidebarDropGuard`
  （`Home/Sidebar/SidebarDropGuard.swift`）が決めて適用する。** SwiftUI 自身のドロップ処理は、フォルダーの
  ドロップの適用で落ち、ほかのドロップも断ったり違う位置にしたりし、カーソルに「+」を付けた
  （[known-issues.ja.md](known-issues.ja.md) の「macOS: フォルダーをフォルダーの間に落とすと SwiftUI の中で
  クラッシュする」を参照）。そのため `List` には `.onInsert`/`.onDrop` を付けない。ガードは、`List` の背後にある
  `NSOutlineView` とそのデータソースにメソッドを足す。
  - データソースの `outlineView(_:validateDrop:proposedItem:proposedChildIndex:)` は、提案された行を、その行が持つ
    マーカー（`SidebarRowMarker`。各行の内容の背後にある見えないビューで、行の `SidebarItemID` を載せる）で読み
    （`SidebarDropOutline`）、行がどこにあるかで行を見分けないので、SwiftUI が自分で足す行（macOS 26 より前の検索
    フィールド）があっても影響しない。確かめるのは、フォルダーやタグの行が兄弟の中で自分の位置にあることだけである。そして項目の行き先を決め（`sidebarDropDestination`）、共通の規則でそこにアクションが
    作れるとき（`feedListInsertAction` / `resolveFeedListDropAction`）だけ受け付ける。そして `setDropItem` で
    その行き先を設定し、「移動」を返す。解決したアクションは覚えておく。アウトラインの `performDragOperation:` は、
    その行き先がまだ同じアクションに解決されるときだけ、それを `applyFeedListDropAction` で適用する。ドラッグ中に
    sync がサイドバーの並びを変えた場合は、強調していたのと違う場所に入れず、ドロップを拒否する。
  - フォルダーはフォルダーの間にだけ入る。フォルダーの上や中（その行、その中のフィード）はそのフォルダーの
    すぐ後ろ、Folders の見出しは先頭になる。ドラッグ中のフォルダーのすぐ前と後ろにも線が出て、落としても
    順序は変わらない。
  - フィードは、フォルダー・「フォルダーなし」・タグの行の上か、フォルダーや「フォルダーなし」のフィードの間に
    入る。タグの下のフィードのコピーは、そのタグとして扱い（Compose や iOS と同じく共有の
    `FeedListDropTarget.FeedInTag`）、タグ自身の行を強調する。それ以外（フィード行の中）は拒否し、アウトラインが
    次の候補の位置を提案し直す。
  - ほかの型のドラッグは、そのまま SwiftUI の実装に渡す。
- フィードバックはアウトライン自身のものを使う。挿入線、ドロップ先の行全体の強調、スプリングロード（フィードを
  重ねた閉じたフォルダーやタグが開く）。フォルダーのドラッグでは何も開かない。これはアウトラインの `expandItem:` で
  断る。SwiftUI のアウトラインは
  `expandItem:` で行を開いたことを記録するので、断ればサイドバーの状態は変わらない。SwiftUI は自分の開閉状態を
  別の経路で反映するので、ドラッグ中に SwiftUI が求めた展開は行われる。カーソルはシステムのまま。何も起きない
  ドロップは拒否され、項目は元の位置に戻る。禁止カーソルは出さない。
- タグの下のフィードのコピーには、専用の ID（`TagFeedRowID`：タグの ID + フィードの ID）を付ける。フィードの ID の
  ままだと、アウトラインがコピーと本体を 1 つの項目と取り違え、別の行を強調したり、存在しない位置を提案したりする。
- SwiftUI の内部が変わってガードを取り付けられないときは、サイドバーのドラッグ＆ドロップが何も起きなくなる
  （落ちない）。移動とタグ付けはコンテキストメニューで行える。アウトラインはあるのに取り付けられないときは、
  fault のログ（`SidebarDropGuard` カテゴリー）を残す。
  `KeryxTests/SidebarDropGuardTests.swift` がサイドバーと同じ形の `List` を載せてガードの前提を確かめるので、
  そうした変化は CI で分かる。

### サイドバー（iOS）

iOS のサイドバーは SwiftUI の `List` ではなく UIKit の `UICollectionView` のリストで描く
（`Home/Sidebar/SidebarCollectionView.swift`、`UIViewControllerRepresentable` で包む）。サイドバー自身が
コレクションビューのデリゲートを持つためで、理由はドラッグ＆ドロップにある（後述）。`FeedListView` は両プラット
フォーム共通の外枠（ツールバー、シート、アラート、名前変更の自動キャンセル）を持ったまま、
行の部分だけを差し替える。`#if os(macOS)` ではソースリスト、iOS ではコレクションビューになる。`.searchable` の
検索欄はここでは macOS だけに付ける。iOS では `ArticleListView` に付ける——検索が絞り込む中身を表示するカラムで、
HIG が「表示中のビューの検索」に勧める位置であり、メールも同じ配置である。compact 幅ではサイドバーの検索欄の
結果が画面外のカラムに出てしまうためだ。iOS では `isPresented` を `HomeViewModel.searchBarVisible`（Android の
狭いレイアウトで検索バーを開閉するフラグ）と双方向に結び、compact 幅で検索へのフォーカス要求があれば、まず
記事一覧を前面に出す（`CompactSearchNavigation`）。

- **データの流れ。** `FeedListView.body` が `SidebarRenderState` を作る。中身は `SidebarOutline`（セクションごとの
  木構造と展開状態）、各行の `SidebarRowContent`（タイトル、アイコン、エラー状態、エコーのハイライト、名前
  変更中か）、表示する選択、名前変更中・色選択中のキーで、どれも `Home/Sidebar/` にある UIKit に依存しない
  モデルから作り、`KeryxTests` でテストしている。コントローラーはこれを 3 段で反映する。構造が違うセクションの
  スナップショットだけを適用し、次に内容が変わった行だけをその場で再構成し（スクロール位置や、入力途中の名前など
  セル内の SwiftUI の状態が残る）、最後に選択を合わせる。アイテムは文字列だけで作る `SidebarItemID` で、
  diffable data source が求める `Sendable` を満たす。
- **未読数。** 未読数はあえて `SidebarRenderState` に含めない。記事を 1 件読むたび、更新中にフィードを 1 件
  取得するたびに変わるため、`FeedListView.body` で読むと、そのたびにアウトラインと全行の内容を作り直すことに
  なるからである。代わりにコントローラー自身が `HomeObservable` の 5 つの未読数を観測し
  （`withObservationTracking`。変更のたびに登録し直すので、まとまった変更は 1 回の読み取りにまとまる）、
  `SidebarUnreadCounts` のスナップショットにして、表示する数が変わったセルだけを再構成する
  （`SidebarUnreadCounts.changedItems`。行からどの数を出すかは `SidebarItemID.unreadSource` が、macOS の
  ソースリストの行と同じ `SidebarUnreadSource` に対応付ける）。行は常に最新のスナップショットから構成する。
  ドラッグ中は再構成を控え、ドラッグ終了時の強制適用でセルを追いつかせる。
- **セクションとヘッダー。** グループは macOS と同じで、すべて／スター付き（ヘッダーなし）、フォルダー、常にある
  「フォルダーなし」、タグ。ヘッダーは補助ビューではなくセクションの*先頭のアイテム*にする
  （`headerMode = .firstItemInSection`）。ドロップ先にできるのはアイテムだけだからである。フォルダーとタグの
  ヘッダーはヘッダー型のアウトライン開閉で畳め、macOS と同じ `@AppStorage` のフラグを使う。フォルダーとタグの行は
  セル型の開閉なので、行をタップすると選択になり、シェブロンだけが開閉する。開閉は
  `toggleFolderCollapsed`/`toggleTagExpanded` に渡し、ビューモデルが新しい状態を出すまでは要求した状態を
  覚えておく。その間に別の更新が来ても行が畳み戻らないようにするためである。
- **行。** 各行は `UICollectionViewListCell` で、共通の `SidebarRowLabel` を `UIHostingConfiguration` で載せる。
  未読数は `UICellAccessory.label`。幅が compact のときは inset grouped、regular のときはサイドバーの見た目に
  なる。背景の設定で、選択とドラッグ中のドロップ先を `SelectionColor` で塗って文字とアイコンを白にする。選択中の
  フィルターの別のコピーに付けるエコーは塗らず、タイトルとアイコンを `AccentColor` にするだけにする（選択色の
  薄い塗りは、明るいリストではくすんで見える）。それ以外では、載せた内容はその状態でシステムのセルが使う文字色に
  合わせる。タップは `List` の
  ときと同じ `CompactSidebarSelection` のルールで処理する。
  畳んだサイドバーが選択を表示しないとき（iPhone で一番手前の列のとき）は、エコーも出さない。
- **通知センター行の上まで。** リストはナビゲーションバーと左右のセーフエリアの下には広げる
  （`.ignoresSafeArea(edges: [.top, .horizontal])`）が、下端に固定した通知センター行の上で終える。この行は
  SwiftUI の safe-area inset（`safeAreaInset(edge: .bottom)`）で、UIKit 側の inset には伝わらないため、
  行の下まで広げると最後の行を行の上までスクロールできなくなる。
- **コンテキストメニューは `UIMenu`** で、`contextMenuConfigurationForItemsAt` から返す
  （`Home/Sidebar/SidebarContextMenus.swift`）。項目、順序、有効・無効、チェックは macOS の SwiftUI メニューと
  同じにしている。セル内で SwiftUI の `.contextMenu` を使うと、セル自身の持ち上げやドラッグと競合する。
  メニューを開いてもその行は選択しない（システムアプリや Android の長押しメニューと同じ）。メニューは長押しした行そのものから
  組み立てるので、選択中の行が何であっても、操作は長押しした行に対して行われる。エラー中のフィードのメニューには、
  理由（見つからない、または取得エラー）をタイトルとして付ける（行の警告アイコンには、タッチではホバーのツールチップがない）。
  メニューの押下ハイライトと閉じるときの対象は `ContextMenuPressHighlight` の透明なビューにし、プレビューには
  押し始めに描いた行の画像を使う。UIKit の既定どおり行そのものをハイライトすると、押してから遅れて認識された
  スワイプがジャンプして始まる
  （[known-issues.ja.md](known-issues.ja.md) の「iOS: スワイプを始めると行がジャンプする」）。
  メニューを出している間、押したセルは隠す。
- **名前変更**は、フォルダー・タグ・フィードのいずれも、作成と同じフォームシート（`NamePromptSheet`。ナビゲーション
  バーに「キャンセル」と「保存」、名前欄の末尾にクリアボタン）で行い、行の中での編集にはしない。セル内の Esc 前提の
  エディターはタッチに合わず、取り消しは HIG どおりシートの「キャンセル」とするためである。シートは
  `SidebarDialogState.renamingRowKey` が実在する行を指している間表示される（メニュー・スワイプ・キーボードはすべて
  `startRename` を通る）。`SidebarRenameTarget` が行をシートの編集対象に解決し、規則は共有の `inlineRenameValidation`
  に従う。macOS は `InlineRenameField` のまま。
- **ドラッグなしの並べ替え。** スクリーンリーダーはドラッグできないので、フィード行とフォルダー行には VoiceOver の
  「上へ移動」「下へ移動」を、動かせる方向にだけ出す。範囲は Compose と同じ（フィードは所属フォルダーグループ内または
  フォルダーなしのフィードの間、フォルダーはフォルダーの間。タグ配下のフィードのコピーとタグ自体は動かさない）。
  `SidebarReorderTargets` が共有の `reorderTargetWithinScope` で移動先を求め、ドロップ完了時と同じ更新を適用する。
  動かせる方向は `SidebarRowContent` に含めるので、並べ替えで隣の行の選択肢が変われば、その行が再構成される。
- **引っ張って更新。** サイドバーを引き下げる（記事一覧と共有する `ListPullToRefresh` を通した `UIRefreshControl`。フィードがあるときだけ付く）と、全フィードを更新して
  同期する（`HomeViewModel.pullToRefreshAll()`。「すべて更新」と同じ処理で、`pullRefreshingFilters` には `All`
  フィルターとして記録される）。インジケーターは更新が終わるまで出続け、続く同期の完了は待たない。iOS ではナビゲーションバーの「すべて更新」
  ボタンの代わりになる（同期・追加・設定のボタンは残る）。iPad のキーボードでは、Feed メニューの ⌘R も使える。
- **スワイプ操作。** フィード行は「購読解除」と「名前変更」、フォルダー・タグ行は「削除」と「名前変更」を末尾側への
  スワイプで出す（`SidebarSwipeActions`、`trailingSwipeActionsConfigurationProvider`）。どれもコンテキストメニューの
  同じ項目と同様に、シートか確認を開くだけなので、フルスワイプは無効にしている（先頭の操作が破壊的なため）。
  ドラッグ中は何も出さない。
- **タグの色**は長押しメニューから変える。「色を変更 ▸」を開くと色見本がパレット（`.displayAsPalette` の `UIMenu`）で
  並び、各色は `TagColorNames` の名前を持ち、現在の色にチェックが付く。iOS にポップオーバーはない（iPhone では
  向かないため）。タグの色の丸は飾りにすぎない（macOS は丸のポップオーバー `TagColorPicker` のまま）。新規タグ
  シートの色見本（macOS のポップオーバーと共通の `TagColorSwatchRow`）は 44pt のタッチ領域で、色名が読み上げられる。
- UI テストはアクセシビリティ識別子で行を探す。行は `feedListRowSelectionKey`、ヘッダーは `header:<section>`。
  矢印キーは macOS と同じく `HomeView` のキー処理が受け持つ（コレクションビューは `allowsFocus = false`）。

**ドラッグ＆ドロップ**は macOS や Compose と同じ共有ルールを使い、このサイドバーを SwiftUI の `List` にしない
理由でもある。iOS の `List` 自体が `UICollectionView` で、そのドラッグ＆ドロップのデリゲートは SwiftUI が内部で
占有している（`CollectionViewListDragAndDropController`）。そのため行の `.onDrop`/`.dropDestination`、`List`
全体の `.onDrop`、同じリストの別の場所からドラッグした項目への `.onInsert` は一切呼ばれず、動くのは 1 つの
`ForEach` 内の `.onMove` だけである。さらにドラッグの開始時に*別の*行の `.onDrag` プロバイダーまで呼ばれるので、
ドラッグ中の項目を副チャネルに記録しても上書きされてしまう。そこでメモアプリと同じく、コレクションビュー自身が
デリゲートを持つ（`Home/Sidebar/SidebarCollectionViewController+DragDrop.swift`）。対応付けは UIKit に依存しない
`SidebarDropResolver` が行う（`KeryxTests` でテストしている）。

- **ドラッグ中の行はドラッグ項目の `localObject`** で、`SidebarDragContext` はセッションの `localContext` で
  受け渡す。セッションはアプリ内に限り、アイテムプロバイダーはデータを持たない。ドラッグするのは持ち上げた行
  だけで、ヘッダー、すべて／スター付き、タグ、名前変更中の行はドラッグしない。
- **行の上か、行の間か。** フィードをフォルダーの行（上 1/4 はその上の行間のまま）、「フォルダーなし」の
  ヘッダー、タグの行、タグの下のフィードのコピー（そのタグとして扱う。`FeedListDropTarget.FeedInTag`）に重ねると
  `.insertIntoDestinationIndexPath` を提案し、セルのドロップ状態で `SelectionColor` の
  ハイライトを描く。それ以外は行間（`.insertAtDestinationIndexPath`）で、UIKit が隙間を開けて示す。
  行間の位置は UIKit が移動を数えるのと同じく、ドラッグ中の行（フォルダーならその中のフィードも。持ち上げた
  フォルダーはアウトラインが畳む）を除いて数える。開いた隙間の上に指があるあいだ、UIKit はドラッグ中の行自身の
  インデックスパスを返すので、そのときは直前の位置を保つ。ドロップ時のコーディネーターの行き先は本当の隙間で
  ある。どの位置も `FeedListDropTarget` と上下半分に直して `resolveFeedListDropAction` に通し、`nil` なら
  `.forbidden`（タグの行の間、フィードにとってのセクションの先頭、閉じたフォルダーのすぐ下など）、そうでなければ
  `applyFeedListDropAction` で適用する。
- **行の上へのドロップは、プレビューをその行の中央へ縮める**（`UIDragPreviewTarget`）。UIKit の既定は
  ドラッグ中の行のスナップショットをターゲットの bounds いっぱいに合わせるので、ドロップのアニメーションの間
  ずっと、ドラッグ中のフィード名がターゲットのタイトルに重なってしまう。
- **スプリングロード**は、フィードを閉じたフォルダーに入れる位置に来たときにシステムの `springLoadingDelay()`
  のタイマーを始め、発火時にもう一度確かめる。UIKit の `isSpringLoaded` は、開いた行を選択してしまうので使わない。
- **ドロップ自身の結果は `performDropWith` の中で、共有の状態より先に反映する。** UIKit は、そこから戻る時点で
  データソースが結果を映していることを前提にしている。ビューモデルの状態は遅れて届くので、以前はドロップした行が
  着地し、隙間が閉じ、その後で行が動く 2 段階のアニメーションになっていた。`SidebarDropPreview`（UIKit 非依存で
  `KeryxTests` がテストする）が、リポジトリの `reorderIds` と同じ規則でアウトラインを先読みする。あとから届く状態は
  同じ構造なので、何も起きない。
- **ドラッグ中は状態を反映しない**（UIKit のプレースホルダーと隙間を乱すため）。最新の状態はドラッグの終わりに
  反映し、UIKit が畳んだままにする持ち上げたフォルダーもそこで開き直す。

### 記事一覧（macOS）

macOS の記事一覧は、SwiftUI の `List` ではなく、行の高さを固定した `NSTableView` である
（`Home/ArticleTableView.swift`、`NSViewRepresentable`）。iOS は `UICollectionView` のリストを使う
（「記事一覧（iOS）」）。

- **理由。** macOS の `List` も中身は `NSTableView` だが、行の高さは自動計算で、変更を反映するときに、先頭に
  見えている行より上に挿入された行をすべて計測する（`_keepTopRowStableAtLeastOnce` の中の
  `_doAutomaticRowHeightsForInsertedAndVisibleRows`）。先頭の行の位置を保つためである。古い未読記事を
  表示した状態で「未読のみ」を解除したり、全件表示で並べ替えたりすると、数千行が一度に挿入される。
  記事 11,585 件・未読 18 件の環境では、メインスレッドのサンプルの 99.6% がこの計測で、数分間操作を
  受け付けず、UIFoundation の行分割の assert（`-[_NSLineMetrics widthOfSubstringWithRange:]`）でクラッシュする
  こともあった。かかる時間は、アンカー行より上に入る行数だけで決まる。未読記事が全件の先頭近くにあれば、
  同じ操作が 0.4 秒で終わる。
- **固定の高さ。** 記事行の高さはすべて同じ（タイトルは常に 2 行分、フィード名と日時は 1 行分を確保する）
  なので、見本の行を 1 回だけ計測し、それ以外は計測しない。見本は、両方の行に和文と絵文字を入れ、ペインの
  最小幅で測る。各セルは、行を行自身の理想の高さで配置する（`fixedSize(vertical:)`）。セルの固定の高さを
  提案すると、ちょうど 2 行に収まるタイトルを SwiftUI が 1 行で組んでしまうためである。
- **更新。** 行の集合や並び順が変わったら、テーブルを再読み込みし、先頭に見えていた行を、その行番号だけから
  元の画面位置に戻す（`Home/ArticleTableLayout.swift`、`KeryxTests` でテストしている）。そのため、上に挿入
  された行は画面外に入る。新着ピルはこれを前提にしている（`freshSideUnseenCount`）。フィルターを切り替えた
  ときは先頭に戻る。再読み込みとスクロールの間でテーブルのレイアウトを確定させる
  （`Home/ArticleTableReload.swift`）。`reloadData()` はテーブルの frame の縮小を後回しにするため、それより先に
  スクロールすると、縮小が適用されたときに位置がもう一度ずれ、先頭行より上までスクロールされた状態になる。
  行が減ったとき（画面に残していた既読記事が再読み込みで消える、既読を隠す など）に、残った行が空白の中に
  浮いて見えるのはこのためである。行が変わらない変更では、`ArticleRowView` が変わった可視セルだけを描き直す。
- **それ以外は SwiftUI のまま。** 行は同じ `ArticleRowView` をホストしたもので、選択、クリック、コンテキスト
  メニューは行自身が扱う。ペインのフォーカスでは、`List` の中のテーブルと同じくテーブルがファーストレスポンダーに
  なるが、キーはすべてレスポンダーチェーンの上位へ渡すので、`HomeView` のキー処理は変わらない。行の
  ホスティングビューはファーストレスポンダーにならない。`List` と違い、representable は上位のコンテナに付けた
  バインディングではフォーカスされないので、ペインの `.focused` は representable 自身に付け、
  `.focusable(interactions: .edit)` を指定する。既定の指定はシステムの「キーボードナビゲーション」設定（既定で
  オフ）に従うため、そのままではペインにまったくフォーカスが入らなかった。新着数のための表示中の行の報告は、`onAppear`/`onDisappear`
  ではなくクリップビューの表示範囲から作る。ホストされた行は SwiftUI の environment を引き継がないので、
  コンテキストメニューのトラッカーは明示的に渡す。`List` なら自動で付いた、ツールバー下のソフトな
  スクロールエッジ効果は `scrollEdgeEffectStyle` で指定する。

### 記事行のスワイプ

記事行は iOS、macOS、タッチが主入力の Android でスワイプできる（`external-spec.ja.md` §9「記事行の
スワイプ」）。先頭側からは既読/未読、末尾側からはスターの付け外し。各辺に出す操作とその実行は `:shared` で
1 か所に決め（`ArticleSwipeActions.kt`、`HomeViewModel.performSwipeAction`）、各 UI は見せ方だけを受け持つ。

- **iOS。** 記事一覧のコレクションビューが、リスト構成のスワイプの提供元から各辺に `UIContextualAction` を
  1 つ返し、フルスワイプでも実行する（`Home/ArticleCollectionView.swift`）。`ArticleSwipeActionStyle` が記号、
  色、ラベルを返す。記号は操作後の状態を表す（スターを外す操作だけは、Mail の旗を外す `flag.slash` に
  ならって `star.slash`）。色はアクセントカラーと、スターは Mail の旗と同じオレンジ（ボタンのアイコンは常に
  白で、行の星の黄色ではコントラストが約 1.5:1 しかないため）。ラベルはコンテキストメニューと同じもの。
  ボタンはアイコンだけにする。タイトルを付けるとボタンが広がり、iOS 26 からはアイコンの下に表示される。
  ラベルは代わりに画像のアクセシビリティラベルに入れ、VoiceOver がアクションの名前として読む。
  - *行の長押しメニューは、コレクションビューのデリゲートを通す。* 指を置いている間に行そのものを
    ハイライトするメニューでは、押してから遅れて認識されたスワイプが、ジャンプして始まる
    （[known-issues.ja.md](known-issues.ja.md) の「iOS: スワイプを始めると行がジャンプする」）。そこで
    デリゲートは、ハイライトを `ContextMenuPressHighlight` の透明なビューに向け、プレビューに行の見た目
    （`ArticleRowLabel`）を出す（`ArticleRowMenu.configuration`）。項目と動作は macOS と同じ
    （`ArticleRowMenuState.items`、`ArticleRowMenu.perform`）。
  - *行へのタップは `Button` ではなく、リスト自身の選択で受ける。* セルにホストしたボタンは UIKit より先に
    タップを取るので、ある行のアクションが出ている間に別の行をタップすると、その行が開いてアクションが
    出たまま残っていた。コレクションビューは選択を許可し、`didSelectItemAt` で行の `onSelect` を呼んで、
    リストの選択はすぐ解除する（選択の描画は行が担う）。開いているアクションを閉じるタップはここに届かない
    ので、Mail やメモと同じく閉じるだけになる。VoiceOver には、`ArticleRowView` がボタンのときと同じ
    1 つの起動できる要素を渡す。
- **macOS。** 記事テーブルの `tableView(_:rowActionsForRow:edge:)` が各辺に `NSTableViewRowAction` を 1 つ
  返す（`Home/ArticleTableView.swift`）。Mail のメッセージ一覧と同じ仕組みで、ボタンの描画、行のスライド、
  フルスワイプは AppKit が行う。AppKit は行アクションのボタンをタイトルの幅まで広げる（「既読にする」で
  約 125pt、「Mark as read」で 157pt。Mail は 85〜105pt）ので、タイトルは空にし、ラベルは画像の
  アクセシビリティ説明に入れて VoiceOver に読ませる。これでボタンは 48pt になる。`shouldSelectRow` は
  `false` のままなので、行は選択されない。
  - *アクションが出ている間のクリックは、閉じるだけにする。* 行はホストした SwiftUI のボタンなので、
    クリックがテーブルに届かず、アクションが出たまま残っていた。`rowActionsVisible` の間は、
    `ArticleNSTableView.hitTest` がホストした行への左クリックをテーブルに回し、テーブルの `mouseDown` が
    アクションを閉じてそのクリックを消費する（Mail と同じ）。アクションのボタンと、右クリックや
    Control+クリックで開くメニューには手を付けない（Control+クリックも左クリックとして届くので、振り替えの
    対象から外す）。
- **Android。** `ui/home/ArticleRowSwipe.kt` の `Modifier.articleRowSwipe` を、`ArticleRow` が
  `isTouchPrimary` のときだけ付ける。M3 の `SwipeToDismissBox` ではなく、行自身のノードに付ける修飾子
  （`pointerInput`、`drawBehind`、`absoluteOffset`）だけで作る。`SwipeToDismissBox` は、
  [known-issues.ja.md](known-issues.ja.md) の `LazyColumn` の再利用プールのクラッシュの近くにある行に
  ノードを増やしてしまうため。
  - *アームの条件。* ジェスチャーのループは Main パスで動くので、行は `LazyColumn` やドロワーより先に
    イベントを見る。アームするまでは何も消費しない。アームの条件はリーダーのスワイプと同じ
    `swipeArmsHorizontally`（タッチスロップを越え、縦の 1.5 倍以上横に動いた）。縦に固定された
    ジェスチャー、祖先が先に消費したジェスチャー（同じイベントの Final パスで読む。一覧のスクロールや
    ドロワー）、縦のジェスチャーの終了から `SWIPE_AFTER_VERTICAL_LOCKOUT_MS` 以内に始まったジェスチャーでは
    アームしない。この lockout はリーダーの `ArticleSwipeController` と共通の `VerticalGestureLockout` で、
    `ArticleListPaneContent` がすべての行で共有する 1 つを `remember` する。flick を続けると指の下の行が
    毎回変わるため。
  - *ドラッグと離したとき。* アームしたあとは移動を消費する（行のタップと長押しは取り消される）。
    `ARTICLE_SWIPE_THRESHOLD`（56dp）を越えると触覚フィードバックが返り、見えている帯が操作の色の
    控えめな container の色になる（`primaryContainer` に `onPrimaryContainer` のアイコン。スターは、M3 に
    琥珀色の container の役割が無いので、`StarredColor` を帯に 30% 重ねた色に `onSurface` のアイコン）。越えたまま離すと、描かれて
    いる側（`showsLeading`）の操作を実行し、行はアニメーションで戻る。この戻りは次にアームした
    ジェスチャーが取り消す job。戻り終わるまでは帯が離した時点の状態を保つので、行の状態が変わった瞬間に
    反対の操作の表示に変わることはない。
  - 両方の操作は TalkBack のカスタムアクションにもなる。行は狭いレイアウトの `ModalNavigationDrawer` の子
    なので、行の上で始めたはっきり横向きのドラッグは行が先に取る。行以外から始めたドラッグや、ドロワーが
    先に取った斜めのドラッグはドロワーを開く。

### 選択の表示（iOS）

compact 幅（分割ビューが 1 つのスタックに畳まれた状態）では、サイドバーと記事一覧の行はナビゲーションの
リンクなので、どちらも一番手前の列に戻ったときに選択を画面に残さない（`CompactSidebarSelection`、
`CompactArticleSelection`）。`HomeViewModel` の共有の選択は変えない。記事詳細から記事一覧に戻ると、読んでいた
行を中立の灰色で一瞬光らせ、約 0.35 秒で消す。iOS のリストの作法で、Android の中立色のリップルと同じ役割である。

regular 幅（iPad、横向きの大きい iPhone）では、サイドバーと記事一覧のどちらも選択を残し、`SelectionColor` で
塗って文字を白にする。この色アセットは Keryx のティールで、ライトでは Compose 版の選択と同じ `#00897B`、ダーク
では `#00796B` にしている。ダークの `AccentColor`（`#4DB6AC`）の上では白文字が読めない（2.4:1）ため、それより
暗くした。macOS と違い、別のペインにフォーカスがあっても薄くしない。タッチ操作ではフォーカスが副次的に移るだけで、
同じくタッチ主体の Android も薄くしない（`external-spec.ja.md` §9）。

### 記事一覧（iOS）

iOS の記事一覧は、SwiftUI の `List` ではなく、サイドバーと同じ UIKit の `UICollectionView` のリストである
（`Home/ArticleCollectionView.swift`、`UIViewControllerRepresentable` で包む。「サイドバー（iOS）」も参照）。
`ArticleListView` は、ツールバー、検索欄、空の状態、新着の知らせのボタンといった周りのものを受け持ち、
iOS では行の部分だけを差し替える。`List` にしない理由は次のとおり。

- **スクロールを、一覧が持っている行に対して行う。** `List` は `ScrollViewProxy.scrollTo` でスクロールし、
  SwiftUI はそれを後のレイアウトで、その時点で変わっているかもしれない行に対して行う。v0.27.0 は、
  リーダーから pop する際にそうしたスクロールを UIKit が検証するところでクラッシュした
  （`-[UICollectionView _validateScrollingTargetIndexPath:…]` からの `NSInternalInconsistencyException`）。
  このクラッシュは再現できておらず、この変更で止まったとは確認できていない。以降のビルドで同じスタックが
  報告されたら調査が必要で、今の一覧自身のスクロールも原因から外せない。先頭以外の行へのスクロールは
  `UICollectionView.scrollToItem` を通り、そこで同じ検証が走る。しかも 2 回で、2 回目は行の高さが決まった
  後である。
- **スピナー（refresh control）が一覧自身のもの。** SwiftUI は `.refreshable` の一覧のスピナーを
  ナビゲーションバーの下にぶら下げ、列が pop されると外していた。そのため、iPhone の幅でサイドバーから
  戻るたびに一覧を作り直す必要があり、スクロール位置が失われていた。
- **長押しメニューのハイライトの対象を指定できる。** コレクションビューのデリゲートを通す
  （「記事行のスワイプ」）。

仕組みは次のとおり。

- **行。** リスト構成（`.plain`、区切り線なし）と、記事 ID をキーにした差分データソース。各セルは行の
  `ArticleRowView` を `UIHostingConfiguration` で載せ、行が変わったときだけ描き直す。行の描画、選択中の塗り、
  タップは、macOS のテーブルと同じく SwiftUI のまま。中身が変わったときは、画面上の行だけを描き直す。
- **バーの下まで広げる。** 一覧はナビゲーションバーとツールバーの下まで広げ（`.ignoresSafeArea()`）、
  UIKit のナビゲーションスタックの一覧と同じ配置にする。`setContentScrollView` で、バーが一覧のスクロールに
  付いてくる。バーの下から始めると、検索欄の引き出し（iOS 17・18）とスピナーが上の余白を互いに戻し合い、
  引き下げのスピナーがちらついた。
- **下に引いて更新。** サイドバーと共有する `ListPullToRefresh` が、`PullToRefreshAvailability` が許す間
  `UIRefreshControl` を付け、引かれたスピナーを出したまま `HomeObservable.pullToRefresh` を実行する。
- **表示中の行。** 画面上の行を、表示順に、間引いて報告する。スクロールや行の変化に合わせて報告し、一覧が
  ウインドウの外（記事詳細の下）にある間は空にする。
- **スクロール。** `ArticleListView` は `ArticleListScrollRequest` でスクロールを依頼する。フィルタの切り替えに
  よる先頭への移動、画面外の選択（キーボードや記事詳細のスワイプ）、最初に行が出たときの復元した選択、
  新着の知らせのボタンによる移動の 4 つ。コントローラーは、一覧が画面に出た後で最新の依頼だけを実行する
  （出る前は、ナビゲーションバーの高さがまだ余白に入っていない）。行がなくなっていれば捨てる。画面に
  完全に見えている行へはスクロールしない。まだ表示していない行の高さは見積もりなので、スクロールで画面に
  出た行が実際の高さになった後に、もう一度だけスクロールする。先頭にある一覧は、上の余白が決まるまで
  先頭に留まる。

フィルタを切り替えると先頭に戻るが、それは画面上の行が新しいフィルタのものになってからに限る
（`Home/ArticleListTopReset.swift`、`KeryxTests` でテスト）。`HomeObservable.filter` と行は別々のフローで、
どちらが先とも限らずに届くため、切り替えた直後の一覧はまだ前のフィルタの行を持っていることがある。そこで
行はそれを生んだフィルタと対で届き（`HomeViewModel.articlesWithFilter` / `searchResultsWithFilter`）、画面上の
行が現在のフィルタのものかを `HomeObservable.articleRowsMatchFilter` / `searchRowsMatchFilter` が示す。
切り替えへの対応は一度きりで、後から届いたリフレッシュで一覧がスクロールすることはない。サイドバーで同じ
項目を選び直すのは切り替えではないので、一覧はそのままの位置に留まる。

### 記事一覧のタイトル（iOS）

記事一覧の名前は、サイドバーと同じく、どの iOS でも標準の小さいナビゲーションタイトル（inline）で示す
（`ArticleListView` の `navigationBarTitleDisplayMode(.inline)`）。こうすると名前は一覧をどこまでスクロール
してもバーに出ている——大きいタイトルは、最初のスクロール前だけ行の上の領域を取るうえ、iOS 26 以降では
フィルタを切り替えたあとに広げ直せない。フィルタを切り替えたときは最初の行まで戻す（`ArticleListTopReset`）。

システムの検索フィールド（`.searchable(placement: .automatic)`）は、小さいタイトルのときの標準の位置に置かれる。
iOS 26 以降の iPhone では下のバー、それ以外はバーの下の引き出しで、iOS 26 以降の iPad ではこの引き出しは一覧を
下に引くまで隠れている（⌘F でも開ける）。

### iPhone Duo（iOS）

iPhone Duo の外側ディスプレイと、横向きの内側ディスプレイでは、ナビゲーションバー・ツールバー・タブバーが
末尾側の端に 1 本の縦のバーとしてまとめて表示される。`NavigationSplitView` に `.toolbar` で付けたツールバーなら
システムが自動でこう配置する。このアプリはその方法だけを使っているので、Duo 専用のレイアウトコードはない。
iOS 27.1 シミュレーターで計測した結果と、そこから決めたことは次のとおり。

- **ツールバーの優先度。** 縦のバーは、項目が入りきらないと下から順に「…」に入れる。外側ディスプレイの横向き
  では、全既読が真っ先に「…」に入り、検索ボタンは押しつぶされて空の円になっていた。iOS 27 以降、記事一覧の
  項目には `visibilityPriority` を付けている。全既読（よく使う操作）は `.high`、一覧モードのメニュー
  （表示順もここに含む）は `.low` で、HIG が求める順序に従っている。横のバーはこの
  優先度を無視する（並び替えボタンがあった頃の計測では、横向きの内側ディスプレイで幅 360pt の記事一覧の列で
  並び替えと全既読が「…」に入っていた）ので、効くのは縦のバーだけである。iOS 26 以前では、2 つの項目は
  末尾側の 1 つのグループ（`.primaryAction`）のまま。
  `visibilityPriority` は iOS 27 SDK にしかないため、この分岐は `#if compiler(>=6.4)`（Xcode 27）でだけ
  コンパイルされる。リリースは Xcode 27 以降でビルドするので、iOS 27 ではこの分岐を使う。それより古い Xcode で
  ビルドすると、iOS 27 上でも 1 つのグループのままになる。
  どちらでも、項目は同じ末尾側に並ぶ。
- **外側ディスプレイの一覧の上にある帯**（82pt。ナビゲーションタイトルを持たない記事詳細の上は 24pt）は、
  ナビゲーションタイトル用の領域そのものである。システムの設定アプリも、一覧の上に同じ帯を残している。
  そのままにし、ここに記事一覧の小さいタイトルが出る（「記事一覧のタイトル（iOS）」を参照）。82pt は、一覧が
  この領域を空にしていたときに iOS 27.1 で計測した値である。計測し直すには、iPhone Duo シミュレーターの外側
  ディスプレイで、記事一覧の上の帯と記事詳細の上の帯を比べる。
- **縦向きの内側ディスプレイ**（669pt、regular 幅）では、記事詳細だけを表示し、記事一覧は必要なときにその上に
  重ねて出す。これは分割ビュー自身の判断である。`.balanced` に `.doubleColumn` の表示を組み合わせても、一覧の
  理想幅を 300pt にしても、2 つの列は並ばなかった。HIG は独自のコンテナよりシステムのコンテナを使うよう
  求めている。半分折った姿勢でも何もしなくてよい。分割ビューが自分で列を折り目に揃える。
- **未計測：** 内側ディスプレイで 2 つのアプリを並べたときの最小の幅。シミュレーターのリサイズモードは外側
  ディスプレイでしか使えない（そこでは 466pt がすでに最小である）。

### `KeryxSdk`：Swift からの入口

`sdk/KeryxSdk.kt`（appleMain）は、Swift アプリが生成する唯一のもの：
`KeryxSdk.companion.start(newArticlesText:postOsNotification:dataDirectory:openAuthorization:openLoginPage:closeLoginPage:useDataProtectionKeychain:)`
は `suspend` 関数で、データベースの処理を呼び出し元のスレッドでは行わない（上の「起動」参照）。オブジェクトグラフ
（`sharedModule()` + `presentationModule()` + `applePlatformModule(…)`。Koin は内部に隠す）を構築し、DB を開き——
失敗はここで Swift のエラーとして現れ、`startupFailureKind(error:)` が起動失敗画面に出す種類へ直す——`homeViewModel`・`notificationCenter`・
`newArticleNotifier`（新着記事が見つかった更新ごとの新着テキスト。OS 通知の送り先にも渡される）・`syncRepository`・
`settingsRepository`・`cloudSession`・`availableCloudTypes`（このビルドで設定済みの
クラウドプロバイダー。表示順。`CloudStorageAvailability.available`）・`newAddFeedController()`・`handleOAuthRedirect(url)`、
そして Compose の設定・セットアップ画面が今では自前実装ではなく包んでいるのと同じ `presentation/` コントローラ
——`setupController`・`cloudSyncController`・`preferences`（`PreferencesController`）・`opml`
（`OpmlTransfer`）・`opmlController`（`OpmlTransferController`。Swift の `OpmlTransferObservable` が
ミラーする。SwiftUI のファイルメニューは要求を出すだけで、Home 専用の `OpmlRequestPresenter` が設定を
データタブで開き、そのタブが要求を実行する。エクスポートもインポートと同じく、データベースをメインスレッドではなく SDK のスコープで読み、
保存パネルが結果を返すかタブが閉じるまで実行中のままである。報告にはどのエクスポートのものかが付くので、解放済みのエクスポートの遅れた報告が
次のエクスポートを終わらせることはなく、解放後にほかの操作が始まっていれば表示もしない）・`notificationAlerts`・`menuState(…)`（`presentation/menu/computeMenuUiState` への直接
パススルーで、`Commands`／メニュー項目の有効・チェック状態を返す）——を提供する。`startMaintenance()` は、
`domain/StartupMaintenanceTasks.kt` の `runStartupMaintenance` と `domain/BackgroundRefreshLoop.kt` の
`backgroundUpdateLoop` を SDK 自身のバックグラウンドスコープで開始する——アプリがアクティブになるたびに呼ぶ。
冪等なので、繰り返し呼んでも起動時シーケンスが再実行されたり、ループが二重に始まることはない。
`stopRefreshLoop()` は iOS がフォアグラウンドを離れるときにループと未完了の起動時シーケンスを止める（次の `startMaintenance()` でループを再開し、起動時シーケンスは中断されていた場合のみ再実行する）。`runBackgroundRefresh()` は iOS の
バックグラウンド更新の入口で、起動時シーケンスを省いた `RefreshCycleRunner.runIfIdle` の 1 サイクルを
実行する（[background-update.ja.md](background-update.ja.md) 参照）。`importOpenedOpml(xml)` は、アプリがある文書を
開いた状態で起動したとき用に `presentation/settings/OpmlOpenHandler.kt` の `requestOpenedOpmlImport` を包む
（読めなかった場合は `null`。デスクトップ版・Android 版自身の「`.opml` ファイル関連付け」の扱いと同じ）。
インポートを要求するだけで、Home がそれを表示したときに設定 ▸ データが実行する。Apple アプリはこうした文書を
その場で開く（`LSSupportsOpeningDocumentsInPlace`）ため、`AppModel.importOpenedOpml(url:)` は元のファイル（iCloud Drive 上の
未ダウンロードのものもありうる）を `NSFileCoordinator` で読んでから、その内容を渡す。この読み取りはメインアクター外で行うため、
ダウンロード待ちで UI が止まることはない。内容を渡すのは SDK の開始後である。開始を待つのは最後に開いた文書だけで、
1 つの枠に置く（コントローラーも最新の要求しか持たない）。そのため、開始が遅れても失敗しても、その間に開いたファイルを
すべてメモリーに抱えることはない。新しいファイルを開いたときは、すでに渡されて設定 ▸ データを待っている古い文書も
取り下げる（`KeryxSdk.withdrawOpenedOpml`）。そのため、新しいファイルを読んでいる間にセットアップを終えても、
古いほうが取り込まれることはない。SDK は独自の接続・切断を
提供しない。Swift は共有の `CloudSyncController` と `SetupController` を使う。前者は、置き換えの確認が必要かどうかを
`connectionReplacedBy` で UI に伝える。後者にその判定はない。何も接続していない初回セットアップ専用だからである
（macOS ではセットアップと並べて設定を開けるので、セットアップが終わるまでクラウド同期のタブを出さない —
`SettingsNavigation.offersCloudSync`）。どちらも `domain/CloudConnectionService.kt`（どの UI の接続・切断も従うべき順序を保持する）を
呼ぶ：`completeConnect` は別のプロバイダーがまだ選択されていればそれを切断し、認証情報を保存し、プロバイダーを選択し、同期を始める前にローカル設定を
書き込む（セットアップ中なら、これで完了になる）。`tearDown` は切断（トークンを失効）し、同期失敗状態とプロバイダーごとの同期マーカーを消去し、
プロバイダーの選択を解除する。その呼び出しは Keychain でブロックしうるので、各コントローラーが自身の `dispatcher` で
実行する。`dataDirectory` は、
すべてのアプリ用ディレクトリを指定したパスの下に置く（ユーザーの実データを開いてはならないプレビューやテスト向け）。
`openAuthorization` は `((url: String, callbackScheme: String) -> Unit)?`——`null`（既定）ならシステムのブラウザに
フォールバックする。これは、実際にプロバイダーへ接続することのないプレビューやテストが安全に無視できる値。
出荷版アプリは `ASWebAuthenticationSession` を開くクロージャを渡す（上記「`:shared` 内の Apple ターゲット」参照）。
`openLoginPage`（`((url: String) -> Unit)?`）と `closeLoginPage`（`(() -> Unit)?`）は、アプリへ何も返さない Nextcloud の
サインインページを開き、閉じる。`openLoginPage` も `null` ならシステムのブラウザにフォールバックする。
**`start` に渡すコールバック（`newArticlesText`・`postOsNotification`・`openAuthorization`・`openLoginPage`・
`closeLoginPage`）はすべて `nonisolated` な文脈で組み立てなければならない**——Kotlin 側はこれらを自身のバックグラウンド
ディスパッチャから呼び出す（例えばバックグラウンド/起動時の更新で見つかった新着記事を伝える
`NewArticleNotifier` は `Dispatchers.Default` 上で動く）。`@MainActor` な型・メソッドの中で書いた
クロージャリテラルはその分離を引き継いでしまい、Swift 6 はそこに実行時の「実行キューが一致して
いるか」のチェックを入れるため、Kotlin がメインスレッド外から呼ぶとトラップしてクラッシュする。
`close()` は、
まだ DB を読みうるコルーチンをすべて止めて完了を待ってから DB を閉じ、設定の書き込み処理をフラッシュして停止し、
HTTP クライアントを閉じる。`start()` が失敗した場合も、同じようにグラフと `dataDirectory` の上書きを解放する。
`handleOAuthRedirect` は、接続フローがリダイレクトを待ち受けていなければ `false` を返し、そのリダイレクトは破棄する。
`prepareSearchIndex()`（フォアグラウンド起動ごとに 1 回：欠けている行を補完し、`start()` が作れていなければ
先に FTS テーブルを作る。失敗はログに残し、投げない。`start()` 自身も best effort でテーブルを作る）と
`prepareSearchIndexIfAbsent()`（軽量。プロセス起動やバックグラウンドでの起床のたびに呼ぶ用）は、どちらも
Swift の呼び出し元スレッドではなく SDK 自身のバックグラウンドスコープで動く。Koin モジュールが `val` ではなく関数なのは、
Koin のモジュールがシングルトンを定義の中にキャッシュするため。

**SKIE** がフレームワークの Swift API を整える：`suspend` 関数は `async throws` に、sealed 階層は網羅的な `onEnum(of:)` の
switch に、`StateFlow<T>` プロパティは `SkieSwiftStateFlow<T>`（同期的な `.value` を持つ `AsyncSequence`）として Swift に
届く——`@Observable` アダプタはこれを反復する。キャンセル以外の理由で失敗しうるメンバーは `@Throws` を付けているので、
失敗はプロセスの異常終了ではなく Swift で throw されるエラーになる。

### スパイクの計測値（macOS 15、Apple Silicon、release ビルド）

| 項目 | 結果 |
| --- | --- |
| リンク済み arm64 バイナリに対する共有コードの寄与 | 約 18 MB（strip 後 約 11 MB） |
| DB を新規作成する `KeryxSdk.start` | 4〜12 ms |
| 既存 DB での `KeryxSdk.start` | 約 1.5 ms |
| 1 万行の `homeViewModel.articles` が購読開始から Swift に届くまで | 24〜28 ms |
| 並び替えた 1 万行のリストが Swift に届くまで | 約 1 ms |
| Swift から `articles.value`（1 万行）を読む | 1 ms 未満 |

この規模では大きなリストの受け渡しは安価である。実際のリストが一桁大きくなった場合に限り、ページングを検討し直す。
