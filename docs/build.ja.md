# ビルド・パッケージング

[English](build.md)

## 必要環境

- **JDK 25 以上**（`JAVA_HOME` が指す、`./gradlew` を起動する JVM）。
  コンパイル用ツールチェーン（JDK 25）は Gradle の foojay-resolver が自動取得する。
  ただし `:composeApp:run` などの JavaExec タスクは Gradle を起動した JVM で実行されるため、
  それが 25 未満だと実行時に `UnsupportedClassVersionError` になる。
- Gradle は同梱の wrapper（`./gradlew`, Gradle 9.7.1）を使う。
- **Android SDK**（`local.properties` の `sdk.dir`、または環境変数 `ANDROID_HOME`） —
  `:shared` と `:composeApp` の両方が Android library ターゲットを構成しているため、デスクトップ側だけの変更
  であってもルートの `./gradlew build` には SDK の解決が必要。インストールと AVD の作成は
  [setup.ja.md](setup.ja.md) を参照。`:composeApp:compileKotlinDesktop`/`:shared:desktopTest`/`:composeApp:desktopTest`
  のようなデスクトップ限定タスクはこの要件を回避できる。

- **Xcode**（Apple Silicon の Mac のみ）—— `:shared` の Apple ターゲット、つまり `KeryxShared` XCFramework
  （`./gradlew :shared:assembleKeryxSharedReleaseXCFramework`。出力は `shared/build/XCFrameworks/release/` 配下）と、その macOS／
  iOS シミュレータ向けテストに必要。Xcode がない場合（または Linux/Windows）は Gradle がそれらのターゲットをスキップし、それ以外は
  従来どおりビルドされる。
  その帰結として、バグではなく既知の許容済み制約がある：CodeQL ワークフロー
  （`.github/workflows/codeql.yml`）は `ubuntu-latest` 上で動くため Gradle が Apple ターゲットを黙って
  スキップし、Apple ターゲットのソース（`shared/src/appleMain`、`macosMain`、`iosMain`——例：
  `KeychainTokenStorage.kt`、`RawSqliteConnection.kt`、`DatabaseMerger.apple.kt`、`KeryxSdk.kt`）は
  CodeQL のビルドトレーサー下で一度もコンパイルされず、CodeQL の解析対象にならない。

サンドボックス等でツールチェーンの自動ダウンロードが無効化されている場合は、明示的に有効にする:
`./gradlew -Dorg.gradle.java.installations.auto-download=true ...`。

## ビルド・実行

```bash
./gradlew build                       # 全ソースセットのコンパイル + テスト
./gradlew :shared:desktopTest :composeApp:desktopTest  # テストのみ
./gradlew :composeApp:run             # デスクトップアプリを起動

./gradlew :androidApp:assembleDebug        # デバッグ APK をビルド
./gradlew :androidApp:installGithubDebug   # ビルドして接続中の実機/エミュレータへインストール
```

`:androidApp` には `distribution` プロダクトフレーバー次元があるため（後述「Android（APK / AAB）」）、
インストールはバリアント単位のタスクになる —— `installDebug` は存在せず、デバッグバリアントは
`githubDebug` だけ（`playDebug` と `fdroidDebug` は無効化済み）。`assembleDebug` は有効なデバッグバリアントを束ねる
集約タスクとして残っているので、上記のままで動く。

## クラウドストレージとの連携

ビルド時にAPIキーを指定することで、クラウドストレージと連携（同期）ができるようになる。

プロパティーの値は[local.properties.example](../local.properties.example)を参照。
ビルド時にはこのファイルを `local.properties` にコピーして編集すること。

APIキーが指定されていないクラウドサービスは連携機能が表示されない。ただし Nextcloud は例外で、キーもビルド設定も
一切不要（利用者が自分のサーバーを指定してそこでサインインする）なので、F-Droid 版を含むすべてのビルドで常に表示され、
そのためクラウド同期の機能も常に表れる。
**連携できるクラウドストレージは同時に1つのみ**であり、複数のストレージに分散保存はできない。

`shared/build.gradle.kts` の Gradle カスタムタスク（`generateBuildConfig`、desktop 専用の Google Drive 認証情報向けの `generateDesktopBuildConfig`、および Apple 版自身の secret 不要な Google Drive クライアント ID 向けの `generateAppleBuildConfig`——後述の「Apple（macOS / iOS）」参照）で実現している。

以下に各サービスでのAPIキーの取得方法を示す。

本番の Dropbox / OneDrive のアプリ登録を作り直して App Key / Client ID が変わったときは、`release.yml` の
シークレット（`DROPBOX_APP_KEY` / `ONEDRIVE_CLIENT_ID`）と F-Droid のレシピ（下書きと `fdroiddata` のもの）を
一緒に更新すること —— F-Droid がリリースの APK を公開するには、レシピも同じ値でビルドする必要がある
（[`distribution/fdroid/README.md`](../distribution/fdroid/README.md) 参照）。

### Dropbox

1. [DBX Platform](https://www.dropbox.com/developers/apps/create)で連携先アプリを作成
   - すでに作成済みの場合は[App Console](https://www.dropbox.com/developers/apps)から検索
   - "Choose an API": `Scoped access`
   - "Choose the type of access you need": `App folder`
   - これはドライブ内の任意のファイルではなく、アプリ専用フォルダーへのみアクセスを許可する
2. "Settings" で以下を設定
   - "Redirect URIs": `keryx://oauth2/callback`
   - "Allow public clients (Implicit Grant & PKCE)": `Allow`
3. "Permissions" で以下をチェック
   - `files.content.write`
   - `files.content.read`
4. "Settings" 内の "App key" を `local.properties`（[local.properties.example](../local.properties.example) のコピー）に指定

### Google Drive

1. [Google Cloudコンソール](https://console.cloud.google.com)でプロジェクトを作成
2. メニューの「API とサービス」→「ライブラリ」と辿り、「Google Drive API」を探す
   - 検索ボックスに "drive" と入れるか、メニューの「カテゴリ」から「ストレージ」で絞り込み
   - 「有効にする」をクリック
3. メニューの「Google Auth プラットフォーム」→「データアクセス」と辿る（旧「OAuth 同意画面」から名称・構成が変更された）
   - 「スコープを追加または削除」をクリック
   - "Google Drive API" の `.../auth/drive.appdata` をチェック
   - 「更新」をクリックして選択を確定し、データアクセス画面で「保存」をクリックして反映する
   - これはドライブ内の任意のファイルではなく、アプリ専用フォルダーへのみアクセスを許可する
4. メニューの「Google Auth プラットフォーム」→「クライアント」と辿り、クライアントを作成
   - 上部の「クライアントを作成」
   - アプリケーションの種類: 「デスクトップアプリ」
   - 同画面内の「クライアント ID」と「クライアント シークレット」を `local.properties`（[local.properties.example](../local.properties.example) のコピー）に指定

OAuth2 認可後のリダイレクト先は Dropbox のように任意に決められないため、`http://127.0.0.1:<ポート>` のループバックで受ける（アプリ側は `LoopbackRedirectTransport` で一時 HTTP サーバーを立てて受信する）。
フローは PKCE（`code_verifier`）を使うが、**クライアントシークレットも別途必要**。iOS/Android と違い、Google の
「デスクトップ アプリ」の OAuth クライアントは完全なパブリッククライアントとは扱われず、`client_secret` なしのトークン交換・
更新は（PKCE の有無にかかわらず）`invalid_request: client_secret is missing` で拒否される。要求するスコープは
`drive.appdata`（ユーザーの Drive 内のアプリ専用の隠しフォルダー）のみ。開発中は「オーディエンス」タブで公開ステータスを
「テスト」にして、テストユーザーを登録する。

> [!IMPORTANT]
> **「テスト」ステータスのままだとリフレッシュトークンが7日で失効する。** OAuth同意画面の公開ステータスを
> 「テスト」のままにしていると、Googleは発行から7日で失効するリフレッシュトークンを発行するため、Google
> Driveの同期接続はおよそ週1回の再連携が必要になる（アプリ側は `CloudAuthException` の通知センター表示として
> 表面化し、サイレントに失敗するわけではない）。長期運用する場合は「オーディエンス」タブで公開ステータスを
> 「本番環境」に切り替える必要がある（`drive.appdata` は非機微スコープなので、公開にあたってGoogleの
> 機微・制限付きスコープの審査は一切不要。同意画面にアプリ名やロゴを表示したい場合のみ、任意で
> 軽量な「ブランド確認」を行えばよい）。

### OneDrive

1. [Azure Portal](https://portal.azure.com) →「Microsoft Entra ID」→「アプリの登録」→「新規登録」でアプリを登録
   - 「サポートされているアカウントの種類」は「個人用 Microsoft アカウントのみ」を選ぶ。
     これは `core/Constants.kt` の `ONEDRIVE_AUTHORIZE_ENDPOINT`/`ONEDRIVE_TOKEN_ENDPOINT` に
     ハードコードされた **`consumers` テナントセグメントと対になっている**。Microsoft は
     `Consumer` audience の登録による `/common` エンドポイント利用を拒否し、しかもその拒否は
     ユーザーがメールアドレスを送信した後に返るため、不一致は汎用の「認証に失敗しました」として
     現れる。一方だけを変更しないこと。職場・学校アカウントは意図的に非対応で、下記の
     `Files.ReadWrite.AppFolder` が個人用アカウント限定の Graph 権限であるため
     （[sync-architecture.ja.md](sync-architecture.ja.md) 参照）。
2. 「認証」→「プラットフォームを追加」→ **「モバイル アプリケーションとデスクトップ アプリケーション」**:
   - 「カスタム リダイレクト URI」に `keryx://oauth2/callback` を追加する。
   - 「パブリック クライアント フローを許可する」を **はい** にする（OneDrive は PKCE パブリッククライアントで、クライアントシークレットは不要）。
3. 「API のアクセス許可」→「アクセス許可の追加」→「Microsoft Graph」→「委任されたアクセス許可」で **`Files.ReadWrite.AppFolder`** を追加する（ドライブ内の任意のファイルではなく、アプリ専用フォルダーへのみアクセスを許可する）。リフレッシュトークン用の `offline_access` は実行時に要求する。
4. 「概要」の「アプリケーション (クライアント) ID」を `local.properties`（[local.properties.example](../local.properties.example) のコピー）の `onedrive.client.id` に指定する。

OneDrive は Dropbox と同じカスタム URI スキーム（`keryx://oauth2/callback`、`state` で識別）を再利用するため、追加の OS 登録は不要。**クライアントシークレットは不要**（Google と異なり、Microsoft は「モバイル/デスクトップ」登録を PKCE の完全なパブリッククライアントとして扱う）。同期 DB は OneDrive のアプリ専用フォルダー（`/me/drive/special/approot`）に保存される。Dropbox 同様、macOS では `keryx://` がパッケージ済みアプリへルーティングされるため `./gradlew :composeApp:run` では連携が完了しない。macOS で検証するには `createDistributable` で `Keryx.app` をビルドして起動する。

### Android

Dropbox と OneDrive は上記と同じ `local.properties` のキー（`dropbox.app.key` /
`onedrive.client.id`、またはそれぞれの環境変数 `DROPBOX_APP_KEY` / `ONEDRIVE_CLIENT_ID`）を使う。

**Android の Google Drive は別経路** — Play 開発者サービスの `AuthorizationClient` を使う。Google が
Android OAuth クライアント種別に対してカスタム URI とループバックの両リダイレクトを廃止しているため
（`sync-architecture.ja.md` の「Android での Google Drive」参照）。**クライアントシークレットも
バックエンドも不要**で、上記の `googledrive.client.*` キーは Android ビルドには影響しない。
代わりに必要なのは、このアプリの同一性に対して登録された OAuth クライアントである:

1. デスクトップ用クライアントと **同じ Cloud プロジェクト** で（これは重要: `appDataFolder` は
   プロジェクト単位でスコープされるため、プロジェクトを共有していることがスマートフォンと
   デスクトップで同じ同期ファイルを見られる根拠になる）、「Google Auth Platform」→「クライアント」→
   「クライアントを作成」からアプリケーションの種類 **「Android」** を選ぶ。
2. パッケージ名: `works.merc.keryx`。
3. 署名証明書の SHA-1。**実際に端末に届く署名証明書ごとにクライアントを 1 つずつ**登録する:
   - **アプリ署名鍵** の証明書（後述の「リリース（CD）」の「アプリ署名鍵とアップロード鍵の違い」参照）
     — AAB がどの鍵でアップロードされていても、Google は端末に届く前に必ずこの鍵で APK を
     再署名するため、登録すべきはこの証明書であり、アップロード鍵の証明書ではない
     （アップロード鍵の証明書は端末に届くことがない）。GitHub からの sideload 版も Play からの
     インストールも最終的にはこの同一証明書になるので、1 エントリで両チャネルをカバーする
   - ローカルの **debug** キーストア。登録しないと `installGithubDebug` ビルドでは認可がまったく通らない
     （`keytool -list -v -keystore ~/.android/debug.keystore -alias androiddebugkey -storepass android`）
4. クライアント ID もシークレットもプロジェクトには取り込まない — Play 開発者サービスが実行時に
   パッケージ名 + 署名証明書でアプリを照合する。未登録の鍵は、ビルドエラーではなく端末上での
   認可失敗として現れる。

Google Drive が提供されるのは `GoogleApiAvailability.isGooglePlayServicesAvailable` が
`ConnectionResult.SUCCESS` を返す端末——Play 開発者サービスがインストール済みかつ有効かつ最新——に
限られる。それ未満（脱 Google の ROM はもちろん、無効化されている端末や更新が必要な端末も同様）では
どのみち認可リクエストを処理できないため、Dropbox / OneDrive / Nextcloud / ローカルのみが表示される。
`CloudStorageAvailability.android.kt` を参照。

デスクトップでは `keryx://` の受け口に OS レベルの登録手順が必要だった（上記の各サービスの
説明を参照）のに対し、Android は `androidApp/src/main/AndroidManifest.xml` 内のマニフェスト
宣言だけで `keryx://oauth2/callback` のリダイレクトを受け取れる（`scheme="keryx"`
`host="oauth2"` の `ACTION_VIEW` インテントフィルター）。そのため、上記デスクトップの
`./gradlew :composeApp:run` のようなパッケージ済み/未パッケージの区別は無い。エミュレータで
連携を検証するには、OAuth フローを完了させる実用的なブラウザーが必要になる。Google Play システムイメージ
（Chrome 入り）の利用を推奨する。詳細は [setup.ja.md](setup.ja.md) を参照。

### Apple（macOS / iOS）

Dropbox と OneDrive は上記と同じ `local.properties` のキーを使う。どちらも desktop 版と同じ
`keryx://oauth2/callback` リダイレクトを使う PKCE パブリッククライアントなので、Apple 向けに特別な
対応は不要。

**Google Drive だけは自前の OAuth クライアントが必要**——desktop 版の「デスクトップ アプリ」クライアントとは
別物にする。理由は、ネイティブアプリのバイナリに client secret を同梱してはならない一方、Google の
「デスクトップ アプリ」クライアント種別は secret を必須とするため（上記「Google Drive」節参照）。Google が
ネイティブ Apple アプリ向けに用意している答えが **「iOS」**アプリケーションタイプ——secret を一切
要求しない（この種類は iOS/iPadOS 専用ではなく、ネイティブ macOS アプリにも Google 自身が使わせている）。

1. desktop 用（および Android 用）クライアントと **同じ Cloud プロジェクト**で——上記 Android の場合と同じ
   理由：`appDataFolder` はプロジェクト単位でスコープされるため、プロジェクトを共有していることが Apple 版で
   他の端末と同じ同期ファイルを見られる根拠になる。上記「Google Drive」節の Drive API 有効化や OAuth 同意
   画面／スコープの設定も共有されるので、新たに設定することはない。
2. 「Google Auth Platform」→「クライアント」→「クライアントを作成」からアプリケーションの種類
   **「iOS」**を選ぶ。
   - バンドル ID：`works.merc.keryx`（macOS 版と iOS 版は同じバンドル ID なので、
     1 つのクライアントを共用する）。
   - App Store ID・チーム ID は省略可（あとから追記できる）。
3. 作成後に表示される **クライアント ID**（`NNNN-xxxx.apps.googleusercontent.com`）を
   `local.properties`（[local.properties.example](../local.properties.example) のコピー）の
   `googledrive.apple.client.id` に指定する——または `-PgoogleDriveAppleClientId=...` や環境変数
   `GOOGLE_DRIVE_APPLE_CLIENT_ID` でもよい（他のキーと同じ解決順）。これが
   `AppleBuildConfig.GOOGLE_DRIVE_CLIENT_ID` に渡り、`shared/build.gradle.kts` の
   `generateAppleBuildConfig` タスクが `appleMain` にだけ生成する——`generateDesktopBuildConfig` と
   同じ方式だが、このクライアント種別には secret が無いので secret の対になるものは無い。
4. Google の場合、リダイレクト URI を別途登録する必要はない——クライアント ID を逆順にした自分専用の
   カスタムスキーム `com.googleusercontent.apps.NNNN-xxxx:/oauth2redirect` を Google 側が自動的に
   導出する（`googleIosClientRedirectUri`、`data/cloud/GoogleDriveAuthManager.kt`）。
5. **実際に配布する `appleApp/` プロジェクトは `CFBundleURLTypes` を一切登録しない**——共有の
   `keryx` スキームも、ステップ4の Google クライアント専用の逆順クライアント ID スキームも登録しない。
   どちらも、desktop 版が使う経路（ユーザーがシステムブラウザーでサインインを完了した後、OS が
   実行中のアプリに URL を渡す `NSApplicationDelegate.application(_:open:)`）でだけ必要になるもの。
   `appleApp/` は代わりに、どのプロバイダーも `ASWebAuthenticationSession` で認可 URL を開き、
   そのスキームを `callbackURLScheme` パラメーターに渡す（`domain/schemeOf` が接続フロー自身の
   リダイレクト URI から導出するので、Swift 側がスキームを別途ハードコードすることはない）——
   セッション自身がリダイレクトを横取りするため、`CFBundleURLTypes` のエントリは不要になる。詳細は
   [app-architecture.ja.md](app-architecture.ja.md) の「`:shared` の Apple ターゲット」を参照。
   （もし将来 OS 経由のリダイレクト受け取りが必要になった場合は、`CFBundleURLTypes` にスキームごとの
   `<dict>`（`CFBundleURLName` + 1 スキームだけを含む `CFBundleURLSchemes` 配列）を追加する——desktop
   版の Compose パッケージングが `keryx` に対してすでに使っている書式と同じ
   （`composeApp/build.gradle.kts` の `nativeDistributions.macOS.infoPlist.extraKeysRawXml`）——が、
   現在のアプリはこの方式を採っていない。）

`googledrive.apple.client.id` を空にすると Google Drive が Apple 版だけで隠れる——desktop 版や
Android 版それぞれの Google Drive キーには影響しない（逆も同様）。仕組みの詳細は
[sync-architecture.ja.md](sync-architecture.ja.md) の「Apple 版での Google Drive」を、`:shared` の
appleMain の構成は [app-architecture.ja.md](app-architecture.ja.md) の「Apple ネイティブアプリ
（SwiftUI）」を参照。

## Apple アプリ用の String Catalog

SwiftUI アプリは Xcode の String Catalog でローカライズする。この String Catalog は Compose アプリ自身の
`composeResources/values/strings.xml`（英語。ソース言語かつフォールバック）と `values-ja/strings.xml` から生成するので、
ユーザーに見えるすべての文言について、2 つの UI が単一の情報源を共有する：

```bash
./gradlew :composeApp:generateStringCatalog
# -> composeApp/build/generated/stringCatalog/Localizable.xcstrings
# -> composeApp/build/generated/stringCatalog/InfoPlist.xcstrings
```

生成処理は Android リソースのエスケープ（`\n`、`\'` など）を解決し、位置指定のプレースホルダを Apple 形式に変換し
（`%1$s` → `%1$@`、`%1$d` → `%1$lld`）、`<plurals>` を plural バリエーションにする。このファイルはビルド成果物なので、
編集もコミットもしない——変更は `strings.xml` に対して行う。`StringCatalogParityTest`（`desktopTest` で実行され、その前に
カタログが生成される）は、カタログとリソースのキー・複数形・プレースホルダが食い違うと失敗する。

Info.plist の利用目的の説明文も同じ方法で生成する。`strings.xml` の `apple_infoplist_*` キー（現在は
`apple_infoplist_local_network_usage`。家庭内の Nextcloud などローカルネットワーク上のサーバーにアプリが初めて接続するときに、
iOS と macOS 15 以降が表示するローカルネットワーク利用の許可ダイアログの説明文）は、`Localizable.xcstrings` ではなく
`InfoPlist.xcstrings` に、対応する Info.plist のキー（`NSLocalNetworkUsageDescription`）で書き出される。対応付けは
`generateStringCatalog` の `infoPlistKeys` が持ち、対応付けのない `apple_infoplist_*` キーがあるとビルドが失敗する。
`project.yml` の `info.properties` には英語の文言を Info.plist の既定値として置き、`StringCatalogParityTest` がそれと
`strings.xml` の一致を確かめる。

`appleApp/project.yml` の `sources:` は生成済みファイル
（`../composeApp/build/generated/stringCatalog/Localizable.xcstrings` と、その隣の `InfoPlist.xcstrings`）を直接参照するので、
`xcodegen generate` は `build-shared.sh` の prebuild ステップが最後に書き出した内容をそのまま
取り込む——これらのファイルは最初の `xcodegen generate` より前に一度存在してさえいればよい。

**Swift の
呼び出し側は、通常の `Text("Some Label")` のように英語のリテラル文字列をキーとして使うことはない**：
このカタログのトップレベルキーは Android のリソース名そのもの（`home_all_feeds`、`common_cancel` など）
なので、`appleApp/Keryx/Platform/Localized.swift` の `L(_ key: String) -> String` /
`LF(_ key: String, _ args: CVarArg...) -> String` が `String(localized:)` 経由でキーを解決し、すでに
ローカライズ済みの素の `String` を返す——これを `String` を受け取る側の初期化子に渡す
（`Text(L("home_all_feeds"))`、`.help(L("article_star"))`、`.alert(LF("home_delete_folder_confirm",
folder.name), …)` のタイトルなど）のであって、`LocalizedStringKey` を受け取る側のオーバーロードには
渡さない——キーの文字列そのものを表示する意図ではないため。

複数の引数を使う `<plurals>`
（例：「%1$d feed added, %2$d failed」）は、素の plural バリエーションではなく **substitution** として出力する：
素のバリエーションではどの引数が複数形カテゴリを決めるのか判別できず、Xcode が
「Use an explicit substitution instead」と警告するため。カテゴリを決めるのは第 1 引数で、Android の
「数える値を先頭に渡す」慣例に合わせている（`pluralStringResource` に渡す `quantity` でもある）。
Apple アプリは、そのメッセージについては引き続き固定文言の plural ではない
`apple_add_feed_partial_result` を使う（`strings.xml` のそのコメント参照）。

`project.yml` は、カタログのソース言語に合わせて `developmentLanguage: en` を設定する：両者が食い違うと
Xcode はローカライゼーションのエクスポートを拒否し、開発言語はアプリのフォールバック
（`CFBundleDevelopmentRegion`）でもあるため、Compose アプリと同じく英語でなければならない
（日本語のシステムでは日本語、それ以外の言語では英語にフォールバックする）。

このままだと Xcode のローカライゼーション同期が、`Text(L("…"))` の呼び出しごとに
「Skipping extraction of localizable string with non-literal key」と警告する——これらがすでにローカライズ済みの
`String` を渡していることを判別できないため。そこで `project.yml` は `LOCALIZED_STRING_SWIFTUI_SUPPORT = NO` を
設定し（Swift ソースから抽出したい文言は無い——カタログは生成される）、`LF` は書式の取得に
`NSLocalizedString` ではなく `Bundle.localizedString(forKey:)` を使う（同期はこちらも走査対象にするため）。

## SwiftUI アプリ（`appleApp/`）のビルド

`appleApp/project.yml` が正となる情報源で、`.xcodeproj` は生成物であり、コミットしない
（`.gitignore` 参照）。Xcode 本体に加えて **XcodeGen**（`brew install xcodegen`）が必要。

```bash
cd appleApp
xcodegen generate                              # project.yml から Keryx.xcodeproj を書き出す
xcodebuild -scheme Keryx -destination 'platform=macOS' build
xcodebuild -scheme Keryx -destination 'platform=macOS' test
xcodebuild -scheme Keryx -destination 'generic/platform=iOS Simulator' build
```

スキームの Run / Test アクションは Debug 構成を使うため、Swift 側は最適化なし（`-Onone`）でビルドされる。
性能の計測は Debug ではなく Release ビルド（`xcodebuild -scheme Keryx -configuration Release …`、
または Xcode の Product > Profile）で行うこと。Kotlin の XCFramework はどの構成でも Release である。
計測時は実データのディレクトリではなく、環境変数 `KERYX_DATA_DIR` で scratch の DB を指す。

`project.yml` の `prebuildScripts` 項目（`Scripts/build-shared.sh`）が、ビルドのたびに
`:shared:assembleKeryxSharedReleaseXCFramework` と `:composeApp:generateStringCatalog` を自動的に
実行するので、普通にビルドするだけで最新の Kotlin ソースが反映される——別途手動の手順は要らない。
XCFramework の Debug 版は配線しておらず、どの構成でビルドしても Release 版をリンクする。
ただしクリーンチェックアウトでは、Xcode がビルド計画の段階（prebuild スクリプトの実行前）で Release 版
XCFramework の存在を確認し、また `xcodegen generate` はソースとして列挙された String Catalog が
存在しないと実行を拒否するため、先に
`./gradlew :shared:assembleKeryxSharedReleaseXCFramework :composeApp:generateStringCatalog` を
一度実行しておく必要がある（CI も同様）。CI はさらに `KERYX_SKIP_SHARED_BUILD=1` を設定し、
prebuild スクリプトに Gradle を実行させず、両方の出力が存在することの確認だけをさせる。CI は
XCFramework の材料（`shared/` の Apple 用と共通のソース、ルートのビルド設定、Xcode のバージョン）に変更がなければ
XCFramework をキャッシュから復元するが、復元したフレームワークには
Gradle のタスク履歴がないため、そのままでは prebuild の Gradle 実行が全スライスをリンクし直してしまう。
ローカルビルドとリリースビルドでは設定しない。CI はまた、XCFramework の iOS 実機用スライスが要らない場面で
`-PskipIosDeviceSlice=true` を渡す（後述の 2 つのジョブを参照）。実機向けビルドとリリースビルドはこのスライスを
リンクするので、そこでは決して設定しないこと。
`dependencies:`（フレームワークリンク）を `FRAMEWORK_SEARCH_PATHS` や Kotlin/Native の
`embedAndSignAppleFrameworkForXcode` の代わりに使う理由、`KeryxTests` が単体で完結する
（アプリに寄生しない）テストバンドルである理由は、
[app-architecture.ja.md](app-architecture.ja.md) の「`appleApp/` の Xcode プロジェクト」を参照。

### 署名

このアプリのエンタイトルメント（iOS は `Keryx/Keryx.entitlements`、macOS は
`Keryx/Keryx-macOS.entitlements` — 同じ項目に、Sparkle のサンドボックス化されたインストーラーが必要とする
mach-lookup の例外を加えたもの。どちらも `app-sandbox`、`keychain-access-groups` などを含む）は、**実在する Apple Development / Developer ID の証明書とチームでの
署名を必要とする**——アドホック署名（`CODE_SIGN_IDENTITY=-`）では、`CODE_SIGN_STYLE=Manual` にしても
実行可能なサンドボックスビルドを作れない（「requires a provisioning profile」で失敗する）。ローカルで
ビルド・実行するには：

1. `appleApp/Local.xcconfig.example` を `appleApp/Local.xcconfig`（Git 管理外）としてコピーする。
2. `DEVELOPMENT_TEAM`（Apple ID のチーム。無料の「Personal Team」でよい）と `CODE_SIGN_IDENTITY`
   （通常は `Apple Development`）を書き込む。
3. `appleApp/Config/Shared.xcconfig` がこのファイルを `#include?` しているので、次に
   `xcodegen generate` を実行すれば他の変更なしに反映される。

共有拡張（`KeryxShare`、`works.merc.keryx.share`）も署名する。App Group `group.works.merc.keryx` を含む、拡張専用の
開発用プロファイルを使う。Xcode の自動署名は、Xcode でプロジェクトを初めてビルドしたときにこれを作る。コマンドラインでは、
最初のビルドに `-allowProvisioningUpdates` を付けて `xcodebuild` に作らせる。

`Local.xcconfig` が無い場合、`Shared.xcconfig` のアドホックな既定値が使われる——これはコンパイルと
リンクはできるが、サンドボックス化されたバイナリの署名はできない。CI は署名自体を省く（下記）。どちらも
起動できるバイナリにはならない。

### CI

macOS の CI ジョブには Apple ID・チームが無いため、実際に署名したビルドではなく
`CODE_SIGNING_ALLOWED=NO`（コンパイルとリンクは行うがコード署名を完全に省く）でビルドを確認する：

```bash
xcodebuild -scheme Keryx -destination 'platform=macOS' CODE_SIGNING_ALLOWED=NO build
xcodebuild -scheme Keryx -destination 'generic/platform=iOS Simulator' CODE_SIGNING_ALLOWED=NO build
xcodebuild -scheme Keryx -destination 'platform=macOS' CODE_SIGNING_ALLOWED=NO test
xcodebuild archive -scheme Keryx -configuration Release -destination 'generic/platform=macOS' \
  -archivePath "$RUNNER_TEMP/Keryx.xcarchive" CODE_SIGNING_ALLOWED=NO
xcodebuild archive -scheme KeryxMacAppStore -configuration Release -destination 'generic/platform=macOS' \
  -archivePath "$RUNNER_TEMP/KeryxMacAppStore.xcarchive" CODE_SIGNING_ALLOWED=NO
```

Swift のコードには iOS 27 SDK の API（`visibilityPriority`）のための `#if compiler(>=6.4)` の分岐があり、
どちらの Xcode も片側しかコンパイルしない。そのため CI は 2 つの Xcode でビルドする。

- `apple-release-toolchain` ジョブは、Preview のラベル `xcode-27` のランナーで、リリース用のワークフローと同じ Xcode を
  使う。そのため、上のビルドはリリースが出荷する側をコンパイルする。CI には iOS 実機向けのビルドがないので、
  XCFramework の iOS 実機用スライスをここでリンクするのはバージョンブランチ（`v*`）だけである。ほかのブランチでは
  その Kotlin コードをコンパイルするだけなので、リンクの失敗はマージ後に分かる。
- `apple-oldest-supported` ジョブは、アプリの開発環境として対応する中で最も古い `macos-15` で、そこにある最新の正式版
  Xcode 26（執筆時点では 26.3。`select-xcode.sh` が選ぶ）を使う。iOS アプリ（この分岐があるのは iOS だけ）をビルドして
  もう片側をコンパイルし、あわせて macOS 15 で macOS アプリをビルドしてテストする。ランナーが macOS 15 でないか、
  Xcode が 26 でなければ失敗する。iOS 実機用スライスは常にリンクしない。

**リリースをビルドする Xcode。** `apple-release-toolchain`、`release.yml` の `package-macos`、`publish-app-store.yml` の
`publish` は、どれも `xcode-27` で動き、最初に `.github/scripts/select-xcode.sh` を実行する。このスクリプトは
イメージに入っている中で最新の正式版 Xcode を選び、ジョブの残りのステップ用に `DEVELOPER_DIR` を設定する。
バージョンは固定しないので、イメージに新しい Xcode が入れば、ワークフローを変えずにそれが使われる。beta 版は
（パス、または `LicenseInfo.plist` の `licenseType` で判別して）選ばない。beta 版でビルドしたアプリは App Store Connect が
受け付けないため。スクリプトは SDK の下限を確かめず、選んだ Xcode と SDK のバージョンを、実行結果の注記と
ジョブのサマリーに出力する。App Store で iPhone Duo のバッジが付くのは iOS 27.1 SDK 以降でビルドしたアプリ
だけなので、App Store へのリリースでは `publish-app-store.yml` を `submit` オフで実行し、そこで
iOS SDK を確認してから提出すること。Xcode 27 が入っている GitHub ホストのイメージは `xcode-27`
だけ（`macos-26` には 26.x しかない）。通常の macOS のラベルのイメージに入ったら、ジョブをそちらに移す。

Debug ビルドはアクティブなアーキテクチャしかコンパイルせず、Release 限定の設定も通らない。そのため、
それらをリリースより前に通すのは署名なしの Release archive の役目になる：macOS の x86_64 除外と
`SPARKLE_PUBLIC_ED_KEY`（アーカイブしたアプリの `SUPublicEDKey` が空ならジョブは失敗する）。`KeryxMacAppStore` の
アーカイブがあるのは、このターゲットが Sparkle を含まず、`#if` の外に残った updater の呼び出しがこのビルドだけを壊すため。署名と公証は
引き続きリリースジョブでのみ行う（「リリース（CD）」の「SwiftUI macOS アプリ」を参照）。

`KeryxTests`（Swift Testing、単体で完結するテストバンドル）も macOS 上で同じ `CODE_SIGNING_ALLOWED=NO` の
まま実行する。サンドボックス化されたアプリではなく `.xctest` バンドルを生成するだけなので、署名は要らない。
`apple-release-toolchain` ジョブは iOS シミュレータ（イメージにある任意の iPhone）でも実行する。`#if os(iOS)` で
囲んだテストは macOS での実行ではコンパイルすらされないためである。

### App Store 提出用の資料

iOS / Mac App Store 版の掲載文、App Store Connect への回答、審査メモ、提出前チェックリストは
[`distribution/app-store/`](../distribution/app-store/README.md) にある。手でコピーするための下書きで、
ビルドからは参照されない。

これらの資料が前提とするビルド設定は CI が守る。`appleApp/Scripts/verify-store-requirements.sh <Keryx.app>` は、
ビルドしたアプリ、またはそこに埋め込まれた共有拡張（バンドルごとにプライバシーマニフェストを持つ）に、プライバシーマニフェストの
Required Reason API の宣言、ATS の例外（`NSAllowsArbitraryLoads`。
`NSAllowsArbitraryLoadsInWebContent` は無いこと）、`ITSAppUsesNonExemptEncryption = NO`、（iOS では）iPad の 4 方向が
そろっていなければ失敗する。`apple-release-toolchain` ジョブが、iOS シミュレーター向けのビルドと macOS の Release アーカイブに対して実行する。
`--mac-app-store` を付けると、Sparkle の Info.plist キーや埋め込まれた `Sparkle.framework` があっても失敗する。同ジョブは
`KeryxMacAppStore` のアーカイブに対してこの形で実行する。

## パッケージング

成果物は `composeApp/build/compose/binaries/main`（リポジトリルートからの相対パス）以下に作成される。

ビルドできるのは実行中のプラットフォーム向けのパッケージのみで、クロスコンパイルはできない。

```bash
# 実行プラットフォーム依存の実行フォルダ
./gradlew :composeApp:createDistributable

# macOS
./gradlew :composeApp:packageDmg

# Windows
./gradlew :composeApp:packageMsi

# Linux
./gradlew :composeApp:packageDeb
./gradlew :composeApp:packageRpm
```

### Linux パッケージのメタデータ（ライセンス・ホームページ・発行元）

`nativeDistributions` では、jpackage 自身の Linux 既定値では誤った値・空になってしまうメタデータと、
Compose の DSL に対応プロパティが一切無いフィールドを 1 つ設定している。

- `vendor = "Mercury Works"` — 発行元としての名義。アプリ自体の表示名である `appName`（"Keryx"）とは
  別に保持する。rpm の `Vendor:` タグと Windows インストーラーの発行元（Publisher）表示に出る。
- `linux { rpmLicenseType = "MIT" }` — 未設定だと jpackage 自身の既定値であるリテラル `Unknown` が
  rpm の `License:` タグにそのまま入る。
- `licenseFile`（Linux でビルドする場合のみ `System.getProperty("os.name")` で条件付け）— `LICENSE`
  を deb の `/usr/share/doc/<pkg>/copyright` と rpm の `%license` ファイルとしてインストールする。
  Windows の MSI にライセンス同意ページを追加しないよう Linux 限定にしている。
- `linux { debMaintainer = "keryx@merc.works" }` — deb の `Maintainer:` タグに書き込まれるメール
  アドレス。jpackage は設定された `vendor` を前に付けるため、結果として "Mercury Works <keryx@merc.works>"
  になる。未設定だと jpackage 自身の既定値である `<ビルドユーザー>@<ビルドホスト>`
  （CI ランナー自身のアカウント）が入る。個人アドレスではなく role アドレス — 公開される全ての
  `.deb` に恒久的に残り、`apt show` で誰でも読めるため。
- `linux { appCategory = "net" }` — deb の `Section:` / rpm の `Group:` タグ。`.desktop` ファイルの
  `Categories=` にマップされる `menuGroup` とは別物。
- `--about-url` — deb の `Homepage:` と rpm の `URL:` タグにプロジェクトのウェブサイトを入れる。
  Compose の `nativeDistributions` DSL には対応プロパティが無いため、`composeApp/build.gradle.kts` の
  `tasks.withType<AbstractJPackageTask>().configureEach { freeArgs.addAll(...) }` で
  `packageDeb`/`packageRpm` の jpackage 呼び出しに直接追加している。

ただし上記だけでは、Linux の**ソフトウェアセンター**（GNOME ソフトウェア、Ubuntu App Center、
KDE Discover）にライセンスやホームページのリンクは表示されない。これらは
[AppStream metainfo](https://www.freedesktop.org/software/appstream/docs/) を読むのであって、
パッケージの control ファイルは読まない — そもそも `.deb` の control ファイルにはライセンス欄自体が
存在しない。そのため `packageDeb` はビルド後処理（`composeApp/build.gradle.kts` の
`injectDebMetainfo`）も実行する。これは `dpkg-deb -R` でビルド済みの `.deb` を展開し、
`composeApp/packaging/linux/works.merc.keryx.metainfo.xml.in` のプレースホルダーを置換した内容を
`usr/share/metainfo/works.merc.keryx.metainfo.xml` として書き込む（`@DESKTOP_ID@` は jpackage が
パッケージに入れた実際の `.desktop` ファイル名 — `packageName`/ランチャー名から jpackage が導出する
ため、決め打ちにせず展開済みペイロードを走査して見つける。ほかに `@VERSION@`、`@DATE@`）。同じ finalizer は、同じ `.desktop`
ファイルの `Comment=` の直後に `Comment[ja]=` 行も追加する（freedesktop.org の Desktop Entry
Specification が定めるロケール接尾辞キーの慣習に従う）。これにより日本語環境のアプリケーション
メニューでツールチップがローカライズされる — `snap/gui/keryx.desktop` は jpackage 生成物ではなく
独立して管理している静的ファイルのため、同じ `Comment[ja]=` を別途持たせている。両方の編集は
同じ `dpkg-deb -R` 展開の中で行い、`dpkg-deb --build --root-owner-group` による再パックは1回のみ
実行する。`dpkg-deb` が `PATH` に無い場合は何もしない（macOS/Windows のローカルビルドでは
そもそも `.deb` は作られない）。

`.rpm` には同等の metainfo 注入を**行わない** — これは意図的な非対称である。jpackage 自身の
`--resource-dir` は Compose プラグインがタスク実行中にクリアする一時ディレクトリに固定されており、
`.deb` の control ファイル群のように rpm の `.spec` テンプレートを差し替えることができず、
ビルド済みの `.rpm` を再パックするには本プロジェクトが他で依存していない追加ツール
（`rpmrebuild`）が必要になる。とはいえ機能的な欠落ではない：`.deb` と異なり rpm の `.spec`
テンプレートにはもともと `License:` と `URL:` のタグがあるため、`rpmLicenseType` と `--about-url`
だけで `rpm -qi` にも PackageKit 系のソフトウェアセンターにも正しい値が表示される。同じ制約は
`Comment[ja]=` にも当てはまる：rpm 側の `.desktop` エントリは（上記の共通 `description` から来る）
ローカライズされていない `Comment=` のみを持つ。ローカライズ版を追加するには、metainfo と同様に
本プロジェクトが依存しないと決めた `.rpm` の展開・再パックが必要になるためである。

AppStream の metainfo は、`<launchable type="desktop-id">` で指すファイルがインストール後に実際に
`/usr/share/applications` 配下に存在しないと正しく検証・リンクされない。上記の
`linux { shortcut = true }` がここでも意味を持つのはそのためで、これが無いと jpackage 自身の
`DesktopIntegration` は `.deb` に `.desktop` ファイルを一切出さない（その条件は「ショートカットか
ファイル関連付けがあること」）ため、注入した metainfo の `<launchable>` が何も指さない状態になって
しまう。これは `keryx://` カスタム URI スキームの登録方法自体を変えるものではない — 詳細は後述。

### Linux Snap パッケージ

`.deb`/`.rpm`（上記タスクでjpackage経由でビルド）と異なり、Snapは`snap/snapcraft.yaml`から
`snapcraft`で直接ビルドする。同じ`createDistributable`のアプリイメージ
（`composeApp/build/compose/binaries/main/app/Keryx`）を再ビルドせずそのまま`dump`するため、
先に`createDistributable`を実行しておく必要がある:

```bash
./gradlew :composeApp:createDistributable
sudo snap install snapcraft --classic   # 未インストールの場合
platform=amd64   # arm64 ホストでは arm64
sudo env "PATH=$PATH" snapcraft pack --destructive-mode --platform "$platform"
```

deb/rpm（上記「Linux パッケージのメタデータ」参照）と異なり、`snap/snapcraft.yaml` はライセンス・
リンク情報を運ぶのに Gradle 側の手助けを一切必要としない: `license: MIT` と `website` /
`contact` / `issues` / `source-code` のトップレベルキーは、このファイル自体から Snap Store /
`snap info` が直接読み取る——AppStream metainfo のような別ファイルや追加のビルドステップは
関与しない。`contact` と `issues` はメールアドレスか URL のどちらでも受け付け、`website` と
`source-code` は URL のみ（正確なキーの型は
[Snapcraft のリファレンス](https://ubuntu.com/docs/snapcraft/stable/reference/snapcraft-yaml/)を参照）。

`--destructive-mode`はサンドボックスなしでホスト上に直接ビルドするため、ホスト自体が
`snap/snapcraft.yaml`の`base: core24`（Ubuntu 24.04）に一致している必要があり、
root権限も必要になる——さらにホスト環境を変更してしまう可能性がある。`platforms:`には
`amd64`と`arm64`の2エントリが宣言されており、destructiveモードは1回の実行につき1つの
snapしか生成できないため、上記の`--platform`にはホスト自身のアーキテクチャを指定する
必要がある。CI（`release.yml`）は
これを `ubuntu-24.04`/`ubuntu-24.04-arm`（アーキテクチャごとに1つの matrix レッグ）に固定した
専用の `package-snap` ジョブで実行している——`ubuntu-latest` だと GitHub がこのラベルをより
新しい LTS へ切り替えた時点で `base: core24` から静かに乖離してしまうため。`base:` を上げる
ときは両方の `runs-on:` も合わせて上げること。
別のホストでローカルビルドする場合は、代わりに分離されたLXDコンテナ内でビルドする
`snapcraft pack --use-lxd`を使うこと——事前にLXDをインストール・初期化し、現在のユーザーから
アクセスできる状態にしておく必要がある:

```bash
sudo snap install lxd
sudo usermod -a -G lxd "$USER" && newgrp lxd   # newgrpの代わりにログアウト・再ログインでも可
sudo lxd init --auto
snapcraft pack --use-lxd
```

`confinement: strict`（UbuntuのSnap Store配布時の既定）は、`snap/snapcraft.yaml` で宣言したプラグと[拡張機能](https://snapcraft.io/docs/supported-extensions)のみがアプリに与えられる。
AWT/Swing・FlatLaf・Skiko・WebKitGTK が必要とするすべての X11 クライアントライブラリやフォントスタック、GTK 依存を個別に列挙するのを避けるため、スナップは `gnome` 拡張機能を使う。これにより、共通の GNOME/GTK ランタイムライブラリが自動的にステージされる。
`gpu-2404` コンテンツインターフェース（プラグ）は、`libgl1-mesa-dri` を直接ステージする場合に引き込まれる `libllvm17`（約100MB）による肥大化を回避しつつ、Mesa GPU ドライバーを提供する。

スナップ内のトークン保存は、deb/rpm ビルドのように `java-keyring`／Secret Service を経由**しない**。
スナップは `password-manager-service` プラグを**まったく宣言していない**。このインターフェースは
snapd のポリシー上自動接続されないうえ、Snapcraft のレビュアーは原則としてこのインターフェースの
自動接続申請を却下する——セッション内の全シークレットへのアクセスを許してしまい、そのアプリ自身の
ものだけに限定されないためだ（
[NordPass](https://forum.snapcraft.io/t/nordpass-auto-connection-request-to-password-manager-service/50469)
などの申請は「Secret portal を使え」として却下されている。これを前提にする前に、
[store-requests › privileged-interfaces](https://forum.snapcraft.io/c/store-requests/privileged-interfaces/27)
で現在の方針を確認すること）——が、そのポリシーとは無関係に、
このプラグを宣言して利用者に手動 `snap connect` させること自体が無意味だ。スナップ内では
すべてのプロバイダで `LibSecretTokenStorage` を使う（配線は `PlatformModule.desktop.kt` の
`providerTokenStorage`、`platform.isSnap` で分岐）ため、生の Secret Service に落ちる経路が
一切ない——deb/rpm と同じ `KeyringTokenStorage` はスナップ内からは意図的に到達不能である。
つまりこのプラグを宣言しても、アプリのどこもその権限を使わないまま、宣言された特権だけが
無駄に広がる。

`LibSecretTokenStorage` は `org.freedesktop.secrets` を直接叩くのではなく JNA 経由で libsecret を
直接呼び出す実装で、libsecret 自身が（`SNAP_NAME` を見て）スナップのサンドボックスを検知し、
`org.freedesktop.portal.Secret` 経由に自動的に切り替える。実際のトークン JSON は、その portal から
得たアプリ専用のマスターシークレットで暗号化されたローカルファイルに保存される。この portal への
アクセスは `gnome` 拡張機能がすでに付与している `desktop` プラグで足りるため、特権インターフェースも
手動の `snap connect` も不要になる。libsecret（や portal）に到達できない場合、
`LibSecretTokenStorage` は、OS のセキュアストアが使えない場合に他のプラットフォームでもすでに
使っている権限制限付きの平文フォールバックファイルへフォールバックする。`SECURITY.md` 参照。
これは黙って行われるわけではなく、`CloudSession`が通知センターに警告を出す。`error-design.ja.md`
参照。この（`gnome` 拡張機能がすでに前提とするデスクトップ基盤の一部である portal が相手なので、
稀であるはずの）ケースには、逃げ込める特権インターフェースは存在しない——実際の対処法は
`xdg-desktop-portal` とデスクトップ固有のバックエンドを更新することであり、警告の詳細文言も
そう案内している。

**手動検証（CI ではカバーされない——`ci.yml` は Snap を一切ビルドしない）**: `gnome` 拡張機能の
プラットフォーム snap が実行時に `libsecret-1.so.0` を実際に解決できるかは、実行時のみ検証可能な
前提である（lint ステップは `dlopen` を検知できない。後述の `lint.ignore` のコメント参照）。
リリース前に `snapcraft pack --destructive-mode`（または `--use-lxd`）→ `snap install --dangerous`
した結果でクラウド連携を接続し、(a) 通知センターに平文フォールバック警告が出ないこと、
(b) それが `snap connect keryx:password-manager-service` を一度も実行せずに成立すること
（接続すべきプラグ自体が存在しない——上記参照）を確認する。libsecret の解決に失敗していた場合は
`parts.keryx` の `stage-packages: [libsecret-1-0]` が対処法になる。

`home`は、OPMLインポート/エクスポートのファイル選択ダイアログ（`JFileChooser`、
`app-architecture.md`参照）がユーザーのホームディレクトリ配下の非隠しファイルへ
アクセスするためのものである — ただし隠しファイル・隠しディレクトリへのアクセスは
明示的に除外される。そのため、後述の`keryx://` URIスキームと`.opml`関連付けの自己登録
（`LinuxUriSchemeRegistrar`/`LinuxOpmlAssociationRegistrar`）がホスト側の
`~/.local/share/applications`や`~/.config/mimeapps.list`へ届くことは、そもそもあり得ない。
snap内ではそれらのパスに手を伸ばすことすらない — 両レジストラは書き込み先を
`XDG_DATA_HOME` / `XDG_CONFIG_HOME`から解決しており、`gnome`拡張機能がこれらをsnap自身の
書き込み可能領域へ向けているため（次の段落を参照）、書き込みは**成功する** —
ただしホストのデスクトップが決して読まないプライベートディレクトリに対して、である。
いずれにせよ自己登録はホストに対して何の効果も持たず、クラッシュもしない
（失敗した場合は警告としてログに記録されるだけである）。

Snap版のホスト側登録は、代わりに`snap/gui/keryx.desktop`が担う。`x-scheme-handler/keryx`と`.opml`の
MIMEタイプ両方に対する`MimeType=`と`Exec=keryx %u`というフィールドコードを宣言しており、
snapdがインストール時にそれを処理する。一部のデスクトップ環境がローカルファイルを`%u`経由で
`file://` URIとして渡してくる場合に備え、`main()`内で分類前にプレーンなパスへ正規化している
（`normalizeFileUriArg`）。

アプリ自身のデータ（データベース、設定、ロックファイル、ログファイル）も `~/.local/share`
配下に書き込むが、これも strict confinement 下の `home` プラグではブロックされるため、
これらの XDG 変数を snap 自身の書き込み可能領域へリマップしないと起動すらできない。
その大部分は `gnome` 拡張機能がすでに行っている — 拡張機能の
`snap/command-chain/desktop-launch` が `XDG_CONFIG_HOME=$SNAP_USER_DATA/.config`、
`XDG_DATA_HOME=$SNAP_USER_DATA/.local/share`、`XDG_CACHE_HOME=$SNAP_USER_COMMON/.cache` を
**無条件に** export する。

ただし `$SNAP_USER_DATA`（`~/snap/keryx/<revision>`）はデータベースの置き場所としては適切でない。
リビジョン別のディレクトリなので、`snap refresh` のたびに snapd がディレクトリ全体をコピーし、
`snap revert` すると記事データベースごと — `sync_state` の同期管理情報も含めて — 巻き戻ってしまう。
`environment:` ブロックではこれを動かせない。snapd は command-chain の実行**前**に
`environment:` を適用するため、後から走る `desktop-launch` の `export` が勝つからである。
そこで `snap/snapcraft.yaml` は独自の `command-chain` エントリ `bin/keryx-xdg-launch`
（`snap/local/keryx-xdg-launch` から配置。実行ビットを保つ必要がある）を宣言している。
snapcraft はこれを拡張機能側の command-chain の**後ろ**に連結するので、この中で
`XDG_DATA_HOME=$SNAP_USER_COMMON/.local/share`（`~/snap/keryx/common`。全リビジョン共通）を
再 export してからアプリを exec する。`XDG_CACHE_HOME` は拡張機能がすでに
`$SNAP_USER_COMMON` を指しているため、意図的に手を加えていない。
`AppDirs.desktop.kt` はこれらの環境変数を読んでいるため、ソースコードの変更は不要である。

WebKitGTK のネストされたサンドボックス（`bwrap`）は strict confinement 内で起動できないため、
`WEBKIT_DISABLE_SANDBOX=1` がアプリの環境変数ブロックに設定されている。これは記事リーダーの
WebView のレンダラーサンドボックスのみを無効化するものであり、スナップ自身の strict confinement
によるプロセスのホストからの分離は維持される。

`stage-packages` に手動で列挙するのは `libxtst6`（AWT が必要とする X11 の XTEST ライブラリ）と
`libffi8`（JNA 用）の 2 つだけで、残りは `gnome` 拡張機能がカバーする。

**特に WebKitGTK はステージしてはならない。** 拡張機能が接続する `gnome-46-2404`
プラットフォームスナップは、`libwebkit2gtk-4.1-0` とその依存である
`libjavascriptcoregtk-4.1-0` / `libsoup-3.0-0` / `libsecret-1-0` をすでに同梱している。
拡張機能のランチャーがそのスナップの `usr/lib/<triplet>` を `LD_LIBRARY_PATH` に追加し、
さらに `/usr/lib/<triplet>/webkit2gtk-4.1`（injected bundle と
`WebKitWebProcess`/`WebKitNetworkProcess` ヘルパープロセス）をプラットフォーム側へ bind する
`layout` を、スナップ側が何をステージしているかに関わらず自動で追加する。
したがって自前でステージすると、すでにマウントされているライブラリを二重に抱えたうえ
（しかも自前の `.so` とプラットフォーム側のヘルパープロセスを組み合わせることになり、
両者のバージョンが一致している間しか動かない）、WebKitGTK の apt 推移依存クロージャ
（GStreamer の base/good プラグイン群、`libicu74`、`libvpx`、`libwoff1`、`libenchant` …）を
まるごと引き込む。これだけで `.snap` のサイズが同等の `.deb` の約 2 倍に膨らんでいた。

`snapcraft pack` は組み込みの linter 群も実行する。その指摘のうち 1 つは、「修正」ではなく説明が必要なものである:
`library` linter は ELF の `DT_NEEDED` エントリしか見ないため、実行時に `dlopen()` でロードされる
ライブラリを検出できず、JVM 自身のランタイムライブラリ（`lib/runtime/lib/*.so`、
`lib/libapplauncher.so`）を「未使用ライブラリ」として報告する。これらは snapcraft 自身のドキュメントが
「対応するな」と明記している false positive であり、削除すればアプリが壊れる（たとえば
`libfontmanager.so` は JDK のフォント描画ライブラリである）。`snap/snapcraft.yaml` の `lint.ignore` で
これらのパスを個別に抑制している。

**この抑制は、同じパスに対する「不足依存」の検出も同時に無効化してしまう** — スナップに
実行時ライブラリ（X11・フォント・HarfBuzz など）が欠けていることを検出するのが、このチェックである。`stage-packages` やバンドルする
JDK のバージョンを変更した際は、`snap/snapcraft.yaml` の `lint:` ブロックを一時的にコメントアウトして
一度再パックし、新たな不足依存の警告が出ないことを確認してから元に戻すこと。

トップレベルの `title: Keryx` は Snap Store / GNOME Software に表示される表示名で、デスクトップシェルが使う
`snap/gui/keryx.desktop` の `Name=` とは別物。

**strict confinement 下で起動時に見える無害なログ行。** 一見エラーに見えても対応不要な行がいくつか
あり、特に GPU の無い VM ゲスト（VMware など）や、サンドボックスから GL スタックへ到達できない
ホストで見られる:

- `[SKIKO] warn: Fallback to next API` に続く `org.jetbrains.skiko.RenderException: Cannot
  create Linux GL context`、さらに一連の `libEGL warning: ... DRI3 ...` / `... failed to create
  dri2 screen` / `VMware: No 3D enabled`: Skiko（Compose の Skia レンダラー）がまずハードウェア
  アクセラレーション GL を試み、GPU に到達できずソフトウェアレンダリングにフォールバックした
  だけ。3D アクセラレーション付きの `virtio`/`vmwgfx` パススルーが無い VM 内、または
  `gpu-2404` content interface が未接続のホストで発生する。1行目はそのフォールバック自体が
  成功したことを報告しており、アプリは（CPU 描画になるだけで）正しく描画され続ける。
- `/sys/class/dmi/id/chassis_type` / `/sys/firmware/acpi/pm_profile` の
  `Permission denied`: GLib/GTK がハードウェアのシャーシ種別（タブレット/コンバーチブルの
  フォームファクタ推測に使われる）をプローブしようとして、strict confinement の
  デバイス cgroup にブロックされているだけ。GTK は取得できない場合を既に問題なく処理しており、
  このアプリ自身はどちらのパスも読んでいない。
- `GDBus.Error:org.freedesktop.portal.Error.NotAllowed: This call is not available inside the
  sandbox`: 下層のネイティブツールキット（GTK/AWT）が、strict サンドボックスでは提供されない
  xdg-desktop-portal 呼び出しをプローブしているだけ。Keryx 自身のファイルダイアログやメニューは
  `JFileChooser` / `java.awt.FileDialog` / AWT のポップアップを使っており（`external-spec.md`
  の「UI Direction」参照）、portal は一切使っていないため、これはアプリ自身の呼び出しが
  失敗しているわけではない。

デスクトップランタイムの `slf4j` プロバイダは `slf4j-jdk14`
（`composeApp/build.gradle.kts` / `gradle/libs.versions.toml`）であり、dbus-java 自身のログを含む
あらゆる第三者 `slf4j` 呼び出しを `java.util.logging` 経由にルーティングする。`Log.desktop.kt` は
JUL のルートロガーに自前の formatter/handler を仕込んでいる。そのため第三者ライブラリのログ行
（例: dbus-java 自身の `TransportBuilder - Using transport dbus-java-transport-native-unixsocket`）も、
別フォーマットで stderr に出るのではなく、アプリ本体と同じフォーマットで `keryx.<n>.log` に残る。

### Android（APK / AAB）

上記のデスクトップパッケージと違い、APK/AAB は**どの OS からでも**ビルドできる —
クロスコンパイルの制約は無い。

`androidApp` は `distribution` という次元で `github`・`play`・`fdroid` という 3 つの product flavor に
分かれている（`applicationId` は同一）:

- `github` と `play` が異なるのは 1 点だけ: `androidApp/src/github/AndroidManifest.xml` が
  `REQUEST_INSTALL_PACKAGES` を宣言しており、これはアプリ内アップデートのインストーラーが
  `PackageInstaller` セッションを張るために必要
  （[background-update.ja.md](background-update.ja.md) の「アプリ内アップデート」参照）。`play`
  flavor のマニフェストはこの権限を含まない — Play は既にアプリ自身を更新してくれるうえ、Play の
  ポリシーはこの権限を「他のアプリのインストールを主目的とするアプリ」に限定しているため。
- `fdroid` は F-Droid がソースからビルドする flavor（`release.yml` が添付する開発者署名の APK を
  F-Droid のビルドが再現できたときは、アプリ自身の署名のまま公開される —— 「F-Droid への公開」参照）で、
  **Google Play services を一切含まない** ——
  F-Droid の掲載ポリシーが禁止しているため。Play services を必要とするもの（Android の Google Drive）は
  すべて `:androidGms` モジュールにあり、これに依存するのは `github` と `play` だけ。したがって
  `fdroid` は Google Drive を提供しない（Dropbox・OneDrive・Nextcloud・ローカルのみは通常どおり使える）—— Play
  services の無い端末と同じ状態になる。この flavor のマニフェスト
  （`androidApp/src/fdroid/AndroidManifest.xml`）は、`works.merc.keryx.SELF_UPDATE_CHECK` の
  meta-data を `false` にして、どのインストーラーが APK を届けたかに関係なくアプリ内アップデート確認を
  オフにし、`play` と同様に `REQUEST_INSTALL_PACKAGES` も含まない。`ci.yml` はこの 2 点をブランチへの push のたびに
  検証する（マージ後のマニフェストと、この flavor の実行時クラスパスに `com.google.android.gms` /
  `com.google.firebase` / `:androidGms` が無いこと）。

`composeApp`（KMP ライブラリモジュール）には flavor 次元が無く、すべての flavor から同一に消費される ——
`:androidGms` を独立したモジュールにしなければならない理由がまさにこれで、`composeApp` や `shared` の
`androidMain` に Play services の依存を置くと 3 つの flavor すべてに届いてしまう。

```bash
./gradlew :androidApp:assembleGithubRelease -PappVersion=1.2.3   # APK（GitHub Releases）
./gradlew :androidApp:bundlePlayRelease     -PappVersion=1.2.3   # AAB（Play Store 提出用の形式）
./gradlew :androidApp:assembleFdroidRelease -PappVersion=1.2.3   # APK（F-Droid がビルドするもの）
```

出力先はそれぞれ `androidApp/build/outputs/apk/github/release/`、
`androidApp/build/outputs/bundle/playRelease/`、`androidApp/build/outputs/apk/fdroid/release/`（上記デスクトップパッケージの
`composeApp/build/compose/binaries/main` とは別の場所）。`assembleGithubRelease` は既定の `build`
ライフサイクルの集約タスク `assembleRelease`/`build` 経由で到達できる（すべての flavor の release
variant をビルドする）が、`bundlePlayRelease` はどの集約ライフサイクルタスクにも含まれず明示的に
実行する必要がある — 両方の使われ方は後述の「リリース（CD）」を参照。`androidApp/build.gradle.kts`
の `flavorDimensions` を触った後は、`release.yml` を書き換える前に
`./gradlew :androidApp:tasks --all | grep -i release` でこれらのタスク名と出力パスを確認すること
— これらは AGP が flavor／buildType 名から導出するものなので、リネームするとリリースタグを打った
瞬間に初めてワークフローが壊れる。

release variant はすべて **R8** で縮小・最適化・難読化される（`buildTypes.release` の
`isMinifyEnabled` / `isShrinkResources`、`proguard-android-optimize.txt` と
`androidApp/proguard-rules.pro`）。Google Play は DEX の最適化がしきい値を下回るアプリに警告を出すうえ、
R8 で APK はおよそ半分になり、メモリ使用量も下がる。アプリ固有の keep ルールはない。アプリはリフレクションを
使っておらず、使うライブラリ（kotlinx-serialization、WorkManager のワーカー、同梱 SQLite の JNI、
Play services）は自前の consumer ルールを同梱しているためである。`proguard-rules.pro` は行番号を残すだけ
（`SourceFile,LineNumberTable`。ソースファイル名は隠す）。debug ビルドは縮小されないので、release でだけ
起きる失敗 — logcat の `ClassNotFoundException`・`NoSuchMethodError`・`SerializationException` — は
release の APK で確かめる必要がある。リフレクションに頼る依存関係を追加したときは特にそうである。

release ビルドのスタックトレースは難読化された名前で出る。それを元に戻すマッピングは R8 が
`androidApp/build/outputs/mapping/<variant>/mapping.txt` に書き出す。`play` の AAB は自分のマッピング
（`BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map`）を含むので、Play Console は
クラッシュレポートを自分で難読化解除する。`github` と `fdroid` のマッピングは `release.yml` が GitHub
Release に添付する（「リリース（CD）」参照）。トレースを読むには、同じリリース・同じ flavor のマッピングで
retrace する:

```bash
$ANDROID_HOME/cmdline-tools/latest/bin/retrace Keryx-1.2.3-android-universal-mapping.txt trace.txt
```

`androidApp/build.gradle.kts` の `versionCodeOf` は `appVersion` を Android の単一で単調増加する
`versionCode` 整数に畳み込む: `MAJOR*1_000_000 + MINOR*10_000 + PATCH*100 + preReleaseOrdinal`。
`preReleaseOrdinal` は任意の SemVer プレリリースラベル（`-alpha`、`-beta.2`、`-rc.1` など）から
決まる — 裸の `alpha` は `0`、`alpha.N`（`N` は `1..29`）は `0 + N`、`beta`/`beta.N` は
`30`/`30 + N`、`rc`/`rc.N` は `60`/`60 + N`、接尾辞が無ければ `99`。裸のラベルは `.1` の値を
共有せず自身専用の値を持つ — SemVer 自体が `v1.2.0-alpha` を `v1.2.0-alpha.1` より確実に前に
並べるため:

| タグ | `versionCode` |
| --- | --- |
| `v1.2.0-alpha` | `1020000` |
| `v1.2.0-alpha.1` | `1020001` |
| `v1.2.0-beta.1` | `1020031` |
| `v1.2.0-rc.1` | `1020061` |
| `v1.2.0` | `1020099` |

これにより、同じ `MAJOR.MINOR.PATCH` のプレリリースはすべて、その正式リリース自身の
`versionCode` より確実に小さくなり、かつ alpha → beta → rc → 正式版という進行自体も単調増加する
— Google Play は既に見た `versionCode` への再アップロードを拒否するため、2 つのタグが衝突する
方式では両方をテストトラックへ公開することが原理的にできない。`ci.yml` の「Verify Android
versionCode scheme」ステップはまさにこの衝突に対する回帰ガード（`printAndroidVersionCodes` を
使う — `versionCodeOf` はこの `*.gradle.kts` スクリプト内にあり専用のテストソースセットを持たない
ため、単なる標準出力プローブとして用意してある）。

debug バリアントの `versionCode` は `appVersion` 由来ではない: `androidApp/build.gradle.kts` が
debug の出力すべてを固定値 `debugVersionCode`（2,000,000,000 — Play の上限未満で、`MAJOR` の上限が
1999 に制限されている `versionCodeOf` の畳み込みが到達し得ない大きさ）に固定している。ローカル
ビルドは `-PappVersion` を渡さないため、そのままだと低い `versionCode` になり、実バージョン付きの
APK が入っている端末では `installGithubDebug` がダウングレードとして拒否される。release バリアントは
従来どおり。これでも残る失敗（リリース署名の APK と debug 署名の APK は互いに置き換えられない）は
[setup.ja.md](setup.ja.md) の「よくある問題」を参照。

リリース署名は 3 つのソースから、この優先順で解決される — Gradle プロジェクトプロパティ、
環境変数、`local.properties` の順 — 4 つの値はすべて揃って初めて有効になる（一部だけの設定は
未署名/半端な署名結果へフォールバックせず即座にビルド失敗する）。ローカル用のキーストア
生成方法は [setup.ja.md](setup.ja.md) を参照:

| `-P` プロパティ | 環境変数 | `local.properties` のキー |
| --- | --- | --- |
| `androidReleaseKeystorePath` | `ANDROID_RELEASE_KEYSTORE_PATH` | `android.release.keystore.path` |
| `androidReleaseKeystorePassword` | `ANDROID_RELEASE_KEYSTORE_PASSWORD` | `android.release.keystore.password` |
| `androidReleaseKeyAlias` | `ANDROID_RELEASE_KEY_ALIAS` | `android.release.key.alias` |
| `androidReleaseKeyPassword` | `ANDROID_RELEASE_KEY_PASSWORD` | `android.release.key.password` |

3 つのソースのどれも未設定の場合、ビルド自体は成功するが release APK は**未署名**になる
（ビルド警告のみで、debug 署名へのフォールバックは無い）— CI での署名の扱いは後述の
「リリース（CD）」、この設計の理由は setup.ja.md の「ビルドに必要なソフトウェア」を参照。

`playRelease` バリアント全体 —— `:androidApp:bundlePlayRelease` の AAB だけでなく
`assemblePlayRelease` が出す APK も —— は、同じ 3 段の優先順で 2 つ目の**任意**の署名情報も
受け付ける — 上記のアプリ署名鍵とは別の**アップロード鍵**である:

| `-P` プロパティ | 環境変数 | `local.properties` のキー |
| --- | --- | --- |
| `androidUploadKeystorePath` | `ANDROID_UPLOAD_KEYSTORE_PATH` | `android.upload.keystore.path` |
| `androidUploadKeystorePassword` | `ANDROID_UPLOAD_KEYSTORE_PASSWORD` | `android.upload.keystore.password` |
| `androidUploadKeyAlias` | `ANDROID_UPLOAD_KEY_ALIAS` | `android.upload.key.alias` |
| `androidUploadKeyPassword` | `ANDROID_UPLOAD_KEY_PASSWORD` | `android.upload.key.password` |

この 4 つがどれも未設定なら、`playRelease` は単純にアプリ署名鍵で署名する —
ローカルの未公開ビルドとしては正当な選択である。`release.yml` と `publish-play.yml` は
（`-PandroidReleaseSigningRequired=true` により）この 4 つも常に必須とする — このプロジェクトは
Play に専用のアップロード鍵を登録済みであり、それ以外の鍵で署名した AAB は公開できないため。
このプロジェクトがなぜ別のアップロード鍵を使うのかは、後述の「Google Play への公開」を参照。

アプリアイコンは `composeApp/icons/{keryx.icns, keryx.ico, keryx.png}`。トレイアイコンは
`composeApp/src/commonMain/composeResources/drawable/tray_icon*.png`。`tray_icon_outlined.png`
（白グリフ + 黒フチ）は macOS のメニューバーと Linux の SNI パネル用、`tray_icon.png`（フルカラー）は
Windows の通知領域・Linux の AWT フォールバック・ウィンドウ自身のタイトルバーアイコン用。SwiftUI アプリの macOS メニューバーも
`tray_icon.png` を使い（`appleApp/project.yml` が元の場所を直接参照）、テンプレート画像として描画する。これらは
`design/icons/make_desktop_icons.sh` で共有アートワークから生成する
（生成済みファイルはコミットしておくのが望ましい）。

SwiftUI アプリ自身のアイコン（macOS・iOS 共通）は PNG セットではなく Icon Composer 形式の
`appleApp/Keryx/Resources/AppIcon.icon`。ティールのグラデーション背景と、2 レイヤー（`pole.svg`・`waves.svg`）の
グリフで構成し、Liquid Glass・ダーク・ティントの各バリエーションと OS 26 未満向けの平面フォールバックは Xcode が
生成する（ビルドには Xcode 26 以降が必要）。レイヤーの SVG は `design/icons/svg/app_icon_apple_{pole,waves}.svg`
のコピーで、デスクトップ版と同じ大きさ（キャンバス幅の約 65%）のグリフ。波は線（stroke）ではなく塗りの輪郭として
描いている（線の弧だとアイコンのレンダラーが余計な継ぎ目を描くため）。編集は Xcode 同梱の Icon Composer で行い、
2 つの SVG コピーを一致させておくこと。

アプリのストア/メニューカテゴリーは `nativeDistributions` 内でプラットフォームごとに設定している。
macOS は `appCategory = "public.app-category.news"`（`LSApplicationCategoryType`）を使う
（Apple の App Store 分類には単純な「インターネット」に相当する項目が無いため）。Linux は
`menuGroup = "Network;News;Feed;"` を使い、これは生成される `.desktop` ファイルの `Categories=`
にそのまま書き込まれる — `Network` が freedesktop.org のデスクトップメニュー仕様における該当メイン
カテゴリーで、`News` と `Feed` はそれに対応する登録済みの追加カテゴリー。Windows / jpackage には
カテゴリーの概念自体が無い（`menuGroup` はスタートメニューのフォルダ名でしかない）ため、
Windows 側は何も設定していない。

deb/rpm パッケージはシステム側の `.desktop` ファイルを同梱している（`linux { shortcut = true }`。
AppStream の `<launchable>` に必要 — 上記「Linux パッケージのメタデータ」参照）が、
`keryx://` カスタム URI スキームは**登録しない**: jpackage 自身の `.desktop` テンプレートの `Exec` 行には
そもそも `%u` が付かないため、この経路では URI がプロセスに届かないからである。代わりにアプリが初回起動時に
自身を登録し（`LinuxUriSchemeRegistrar`）、
`$XDG_DATA_HOME/applications/keryx-url-handler.desktop`（既定 `~/.local/share/applications`）と
`$XDG_CONFIG_HOME/mimeapps.list`（既定 `~/.config/mimeapps.list`）の関連付けを書き出す。
これにより `createDistributable` の app image や tarball 配置もカバーされる。この 2 ファイルはユーザーの
ホーム配下にあり、**パッケージをアンインストールしても削除されず**、アンインストールフックも無い。実害が無い
わけではない：`mimeapps.list` に残った `[Default Applications]` の関連付けは、もう存在しないランチャーの
パスを `keryx://` の既定ハンドラーとして指し続けるため、除去するまで `xdg-open`（やブラウザーのスキーム解決）
が失敗しうる。除去は手動で行う必要があり、アプリケーションディレクトリの `keryx-url-handler.desktop` を削除し、
`mimeapps.list` から `x-scheme-handler/keryx` の行を取り除く。

> [!IMPORTANT]
> **カスタム URI 連携の確認**: `./gradlew :composeApp:run` ではどのデスクトップ OS でも Dropbox / OneDrive
> 連携が完了しない（macOS は `keryx://` がパッケージ版アプリにルーティングされ、Windows / Linux は起動時の
> 登録がパッケージ版ランチャー以外を意図的にスキップするため）。連携の動作確認は `createDistributable` で
> ビルドしたアプリを起動して行う（詳細は [setup.ja.md](setup.ja.md) の「よくある問題」）。

### `.opml` ファイル関連付け

`.opml` ファイルをダブルクリック（または「Keryx で開く」）すると Keryx が起動して設定 ▸ データを開き、
そこで購読をインポートする。タブ自身のスピナーとインライン結果が出る（`requestOpenedOpmlImport` →
`OpmlTransferController` — 詳細は [app-architecture.ja.md](app-architecture.ja.md)）。初回セットアップ中に
開いたファイルはセットアップ完了後に取り込まれ、読めないファイルはそのタブにインポートエラーを表示する。登録の仕組みは上記の `keryx://` スキームと
同様で、プラットフォームごとに以下のとおり:

- **macOS**: `CFBundleURLTypes` と同じ `infoPlist { extraKeysRawXml }` ブロック内の
  `CFBundleDocumentTypes` でビルド時に宣言する。`LSHandlerRank` は `Alternate` ではなく
  `Default` にしており、単純なダブルクリックで（「このアプリケーションで開く」サブメニューに
  追加されるだけでなく）Keryx が直接起動するようにしている。macOS には OPML 用の組み込み
  システム UTI が存在せず、サードパーティ製フィードリーダーのエコシステムでも統一されていない —
  NetNewsWire は `org.opml.opml`（OPML 自体が Apple の UTI システムより古いため、事実上の標準に
  最も近い）、Reeder は `com.reederapp.opml`、Overcast は `unofficial.opml` を使う。これらの代わりに Keryx 独自の UTI（`works.merc.keryx.opml`）を `.opml` 用にエクスポートすると、他の
  アプリが既に `.opml` 拡張子をこれらいずれかの識別子に紐付け済みの Mac では、Finder の「このアプリケー
  ションで開く」メニューに Keryx が現れなくなってしまう — ファイルはその拡張子に既に紐付いている UTI の
  ほうに解決され、後から競合するエクスポート宣言をしてもその紐付けには勝てない。そのため
  `LSItemContentTypes` には既知の3識別子すべてを列挙し、（Keryx はこれらの識別子の所有者ではなく
  利用者であるため）`UTExportedTypeDeclarations` ではなく `UTImportedTypeDeclarations` で宣言する —
  これにより、ユーザーのマシン上で `.opml` に紐付いている識別子が3つのうちどれであっても
  Keryx がハンドラーとして提示される。
- **Windows**: 起動時に（`registerWindowsOpmlAssociation`）専用の `Keryx.opml` ProgID
  （`HKEY_CURRENT_USER\Software\Classes\.opml` → `Keryx.opml` → `shell\open\command`）で登録する。
  URI スキームと同じ、ユーザー単位で管理者権限不要の仕組み。
- **Linux**: 起動時に（`LinuxOpmlAssociationRegistrar`）*2つ目の* ユーザーレベル `.desktop`
  エントリ（`keryx-opml-handler.desktop`、`Exec=... %f` — URI ではなく素のローカルパス）と、
  `*.opml` グロブを `application/x-opml+xml` に対応付ける shared-mime-info パッケージ XML
  （`$XDG_DATA_HOME/mime/packages/keryx-opml.xml`）を書き出す。このMIMEタイプがディストリビューションの
  `shared-mime-info` パッケージにあらかじめ定義されている保証が無いため。macOS と同様、Linux の
  フィードリーダー間でも OPML の MIME タイプは統一されていないため、`.desktop` エントリの
  `MimeType=` にはもう一つの候補である `text/x-opml`（`OPML_MIME_TYPE_ALT`）も列挙する —
  ただしこちらは `.desktop` エントリのみで、Keryx 自身の shared-mime-info パッケージには含めない。
  こうすることで、既にインストール済みの別のリーダーのパッケージが `.opml` をこちらの MIME タイプに
  紐付けている場合でも、Keryx 自身が `.opml` に対する2つ目の競合するグロブ対応付けを主張することなく、
  Keryx を候補として使えるようにしている。URI スキームと同じゲート: パッケージ版ランチャーからのみ
  登録するため、`./gradlew :composeApp:run` ではこれらのファイルは作成されない。`keryx://` スキームの
  `keryx-url-handler.desktop` と `mimeapps.list` エントリと同様、これらのファイルもユーザーのホーム
  配下にあり、**パッケージをアンインストールしても削除されない** — 同じ「残存関連付け」のリスク
  （存在しないランチャーを指したままのエントリ）があり、同じ手動クリーンアップが必要:
  `keryx-opml-handler.desktop` と `keryx-opml.xml` を削除し、`mimeapps.list` から
  `application/x-opml+xml` と `text/x-opml` の行を取り除く。加えて `$XDG_DATA_HOME/mime`
  （既定 `~/.local/share/mime`）に対して `update-mime-database` を再実行すること —
  `keryx-opml.xml` を削除しただけでは、データベースを再構築するまでコンパイル済みの MIME
  キャッシュが削除済みのタイプを指したままになる。
- **Android**: 上記デスクトップ3OSと異なり起動時の登録処理は一切無く、
  `androidApp/src/main/AndroidManifest.xml` 内の `MainActivity` に対する、さらに2つの
  `ACTION_VIEW` intent-filter として宣言するだけで完結する — このマニフェスト宣言だけで、
  システムの「アプリで開く」選択画面に Keryx が現れるようになる。macOS や Linux と同様、OPML には
  標準化された単一の MIME タイプが存在せず、Android のコンテンツプロバイダーは素の `.opml`
  ファイルを XML 系のタイプではなく `application/octet-stream` として報告することが多い —
  そのため MIME だけで絞り込むと実際のファイルの大半を取りこぼす。MIME ベースのフィルター
  （`application/x-opml+xml` / `text/x-opml` に加え、上記 Linux 節では意図的に外している汎用の
  `text/xml` / `application/xml`）と、拡張子ベースのフォールバックフィルター（`scheme="content"` + `host="*"` +
  `mimeType="*/*"` + `pathPattern=".*\\.opml"`、報告される MIME タイプに関わらず `content://`
  URI のパスで判定する）は、**2つの独立した intent-filter** として宣言している（1つのフィルター内に
  `<data>` タグをまとめてはいない）: Android は同一 `<intent-filter>` 内にある複数の `<data>`
  要素の scheme / host / mimeType / pathPattern を、それぞれ1つの共有マッチ集合にまとめてしまう
  （`IntentFilter.matchData`）ため、いずれか1つの `<data>` タグに `pathPattern` を宣言すると、
  同じフィルター内の他の `<data>` タグの単純な MIME タイプ指定にまで、その `pathPattern` が
  暗黙に適用されてしまう — その結果、MIME タイプは一致していても `content://` のパスが
  `.opml` という拡張子で終わっていない場合（SAF のドキュメント ID は不透明な値であることが多く、
  これはむしろ一般的なケースである）にマッチ自体が失敗し、MIME ベースのタグが実質的に無意味に
  なってしまう。フィルターを分離しておくことで、MIME タイプだけでのマッチが `.opml` という
  拡張子の有無に左右されなくなる。フォールバック側フィルターの `host="*"` は
  飾りではなく必須の指定である — `IntentFilter.matchData` は、フィルターに host が宣言されている
  場合に限って `pathPattern` を評価するため、host が無いとこのフォールバックは実際の
  `content://` URI に対して一切マッチしなくなる（その URI の本当の authority は配信元の
  プロバイダー次第で、例えば `com.android.externalstorage.documents` のように事前には列挙できない）
  — `"*"` は `IntentFilter` が公式にドキュメント化している「任意の host」を表すワイルドカードである。
  `AndroidOpmlOpen.kt` の
  `handleOpmlOpenIfPresent` が着信した `content://` `Uri` を `ContentResolver` 経由で読み取り、
  同じ `MainActivity`/`ACTION_VIEW` の処理を共有するが別の intent-filter を持つ `keryx://` の
  OAuth リダイレクトは除外する。`text/xml`/`application/xml` を受け入れることで、無関係な XML
  ファイルの「開く」候補にも Keryx が並んでしまう。Linux はこれらを宣言しないことで、このトレードオフを
  避けている。不正な入力の扱いも他プラットフォーム
  と同様: 読み取りや `OpmlImporter.import` の失敗は伝播させず、データタブのインラインのインポート
  エラーとして表示する。

## リリース（CD）

`.github/workflows/release.yml` がパッケージをビルドし、インストーラーを GitHub Release に添付する
——**macOS (arm64)・Linux (x86_64 と arm64)・Windows (x86_64)、および Android (ユニバーサル APK)**
（クロスコンパイル非対応のため、アーキテクチャごとにランナーが必要）——と同時に、**Android の AAB を
Google Play へ公開する**（後述の「Google Play への公開」参照）。AAB そのものは GitHub Release には
一切添付しない: ユーザーもアプリ内アップデートも AAB をインストールできない
（`selectUpdateAsset` は `.aab` を絶対に選ばない）ため、AAB の居場所は Play だけである。

Linux arm64 も `known-issues.ja.md` に記載の制約付きで出荷対象になっている: 記事リーダーの
WebView ライブラリが `linux-aarch64` バイナリを同梱していないため、そのアーキテクチャでは
リーダーがネイティブ WebView の代わりに Compose 描画の簡易リーダーにフォールバックする
（フリーズはしない — ブロック構造・インライン装飾・画像を再現し、本物のブラウザエンジンが要る
埋め込みコンテンツは外部で開くボタンになる）。

**ワークフローの lint。** 本節で扱うものの大半（`release.yml`、`publish-play.yml`、`publish-app-store.yml`、
`.github/scripts/`）はリリースやストアへの提出のときにしか動かないため、
`.github/workflows/lint-workflows.yml` が `.github/**` に触れる push のたびに検査する。静的検査は次のとおり:
`.github/scripts/*.sh` に対する `shellcheck`（`ubuntu-latest` に同梱）と、全ワークフローに対する
`actionlint` — 未定義の `inputs`/`matrix`/`needs` 参照、action に存在しない入力、
式の型エラー、そして各 `run:` ブロックの shellcheck 検査。ただし `steps.<id>.outputs.<name>` の綴り
誤りは検出できない（ステップの出力は実行時に `$GITHUB_OUTPUT` 経由で書かれるため）。これらの静的検査に加えて、
`.github/scripts/test-play-tracks.sh` も実行し、`play-tracks.sh` の Play のトラックの規則を確かめる。
この規則が製品版に何が出るかを決めるためである。テストは「Google Play への公開」の表を読むのではなく、
同じ期待値をテスト自身に直書きしているので、規則を変えるときは表・`play-tracks.sh`・テストの期待値を
一緒に変える。さらに `test-publish-play.sh` が、`curl` を差し替えて（鍵はその場で使い捨てのものを
生成する）`publish-play.sh` を最初から最後まで実行し、一部または全部のトラックがスキップされたときに、
どのトラックに公開するか、commit するか、ジョブのサマリーに何を書くかを確かめる。actionlint は
ランナーに同梱されていないので、ワークフローはバージョン固定のリリース tarball をダウンロードし、
直書きした SHA-256 で検証してから使う。更新するときは `ACTIONLINT_VERSION` と `ACTIONLINT_SHA256` を
一緒に変える（ダイジェストはそのリリースの `actionlint_<version>_checksums.txt` に載っている）。
その版がまだ知らないランナーラベル（今は Preview の `xcode-27`）は `.github/actionlint.yaml` で宣言しており、
ワークフローもローカルでの実行もこの設定を読む。ローカルでは Docker で、何もインストールせずに同じ検査を実行できる（イメージのタグは
`ACTIONLINT_VERSION` に揃える）:

```bash
docker run --rm -v "$PWD:/repo" -w /repo rhysd/actionlint:1.7.12
docker run --rm -v "$PWD:/mnt" -w /mnt koalaman/shellcheck:stable .github/scripts/*.sh
bash .github/scripts/test-play-tracks.sh   # jq が必要
bash .github/scripts/test-publish-play.sh  # jq・openssl・bash 4.4 以上が必要
```

フロー:

1. `vMAJOR.MINOR.PATCH` 形式のタグ（例: `v0.1.0`）で GitHub Release を公開する。SemVer 風の
   プレリリース接尾辞を任意で付けられる（例: `v1.2.0-beta.1`）。
2. `release: published` で起動し、先頭の `v` を除去して `-PappVersion` に渡す。
3. ジョブは 8 つ、実行は合計 10 回:
   - 依存関係のない 5 つの `package-*` ジョブが並列に走る: `package-macos`、`package-linux`、`package-snap`、
     `package-windows`、`package-android`。`package-linux` と `package-snap` は
     それぞれ `x86_64`/`arm64` の matrix（前者は `ubuntu-latest`/`ubuntu-24.04-arm`、後者は
     `ubuntu-24.04`/`ubuntu-24.04-arm`）なので、この 5 ジョブで 7 回の実行になる。
   - `attach-fdroid-version`（「F-Droid への公開」参照）と `publish-play`（詳細は後述の該当箇条書き参照）は
     `package-android` にのみ依存する。
   - `deploy-pages` は `package-macos`、`package-linux`、`package-windows`、`package-android` にゲートされ、
     `package-snap` は待たない。

   arm64 側の matrix のジョブは先に `android-actions/setup-android@v3` を実行する — `:composeApp` の Android
   ターゲットは*設定フェーズ*だけでも `ANDROID_HOME` を要求し、`ubuntu-24.04-arm` イメージは `ubuntu-latest` と
   違って Android SDK を同梱していないため。各ジョブの中身:

   - `package-macos` は、ネイティブ SwiftUI macOS アプリ（`appleApp/`）を macOS ランナー上の Xcode でビルドし、
     Developer ID 署名・公証したうえで、`Keryx-<version>-macos-arm64.dmg`、`Keryx-<version>-macos-arm64.zip`、
     Sparkle の `appcast.xml` を添付する。**プレリリースタグの場合は `.dmg` を作らず、`.zip` と `appcast.xml` だけを
     添付する。** Secrets が欠けているとジョブは失敗する——後述の「SwiftUI macOS アプリ」を参照。Compose 版 macOS
     アプリはもうリリースしない。
   - Linux ランナーで（アーキテクチャごとに、jpackage 用の `fakeroot`/`rpm` をインストールした上で）`:composeApp:packageDeb :composeApp:packageRpm` を実行し、`x86_64`・`arm64` それぞれについて `Keryx-<version>-linux-<arch>.deb` と `Keryx-<version>-linux-<arch>.rpm` に加えて **`Keryx-<version>-linux-<arch>.zip`** としても添付する。**プレリリースタグの場合は `packageDeb`/`packageRpm` をスキップし、`.zip` のみを添付する**（後述の Windows MSI と同じ理由）。片方のアーキテクチャの失敗（`fail-fast: false`）はもう片方の成果物を道連れにしない。
   - `package-snap` は独立したジョブで、`snapcraft` の失敗が上記 deb/rpm/zip ジョブの成果物を
     道連れにしないようにしてある（`ubuntu-latest` ではなく `ubuntu-24.04` 系の固定ランナーが必要な
     理由は上記「Linux Snap パッケージ」参照）。こちらも `x86_64`/`arm64` の matrix。
     - **ビルドと添付。**（`sudo snap install snapcraft --classic` の後）`snap/snapcraft.yaml` に
       対して `sudo snapcraft pack --destructive-mode --platform <platform> --output "Keryx-$VERSION-linux-<arch>.snap"`
       を実行し、生成された `Keryx-<version>-linux-<arch>.snap` を添付する — `.deb`/`.rpm` と異なり、
       snapcraft の `version:` フィールドは jpackage のパッケージメタデータのような
       `MAJOR.MINOR.PATCH` 限定ではないため、**プレリリースタグでもスキップせず添付する**。
       `--platform`（`amd64`/`arm64` という snapcraft 自身の語彙 — 出力ファイル名の `<arch>` は
       `.zip`/`.deb`/`.rpm` に合わせて `x86_64`/`arm64` と綴る）は、`snapcraft.yaml` の
       `platforms:`（core24 での旧 `architectures:` の置き換え）に複数のエントリを宣言した時点で
       必須になる: `--destructive-mode` はサンドボックス無しでホスト上に直接ビルドするため、
       1回の実行で複数のスナップを作ることを拒否し、matrix の各レッグがどのプラットフォームを
       ビルドしているかを明示する必要がある。
     - **Snap Store への公開。** GitHub Release への添付の後、同じジョブは**Snap Store へのスナップ
       公開**も行う（`snapcraft upload --release=<channel>`。後述の `SNAPCRAFT_STORE_CREDENTIALS`
       シークレットが設定されている場合のみ実行）— アーキテクチャごとに1回ずつ実行され、
       それぞれがそのチャンネル配下に独自のリビジョンを作る。
     - **チャンネルの選択。** タグにプレリリース接尾辞が付いている**か** GitHub Release 自体が
       プレリリースとしてマークされている場合に `edge`、それ以外は `stable` になる（上記の
       deb/rpm/msi のスキップ判定はタグ接尾辞のみで決まるが、Snap Store のチャンネル判定と Play の
       トラック判定だけは Release 側のプレリリースフラグも見る——チャンネルを誤って `stable` にすると
       snapd 自身の自動リフレッシュで全 Store ユーザーに配信されてしまい取り消せず、Play の製品版の
       リリースも同じく停止はできても取り消せないため。後述の「Google Play への公開」参照）。接尾辞の無い
       タグはメジャーが 0 の間でも正式リリースなので（後述の「GitHub Release のフラグ」参照）、
       接尾辞の無い 0.x のリリースは `stable` になる。
   - Windows ランナーで `:composeApp:createDistributable :composeApp:packageMsi` を実行し（`windows-latest` には互換性のある WiX Toolset（v3/v4/v5）がプリインストール済みのため、別途 WiX のセットアップ手順は不要。[setup.ja.md](setup.ja.md) 参照）、`Keryx-<version>-windows-x86_64.msi` に加えて **`Keryx-<version>-windows-x86_64.zip`** としても添付する。**プレリリースタグの場合は `packageMsi` をスキップし、`.zip` のみを添付する** — MSI の `ProductVersion`（後述）は数値のみでなければならず、同一の対象バージョンに属するプレリリースはすべて同じ `ProductVersion` に潰れてしまうため、固定の `upgradeUuid` の下では WiX が後続のプレリリースや最終的な正式版を「アップグレード」として認識できない。
   - Ubuntu ランナーで `:androidApp:assembleGithubRelease`、`:androidApp:bundlePlayRelease`、
     `:androidApp:assembleFdroidRelease` を実行し、
     APK は `github` flavor（`REQUEST_INSTALL_PACKAGES` を持つ——アプリ内アップデートがこの上に
     上書きインストールするため。上記「Android（APK / AAB）」参照）から、AAB は `play`（Play Console
     提出用の成果物で、この権限を持ってはならない）から生成する。Android 版はデスクトップの
     インストーラーとは異なり、プレリリースタグでもビルドする — `versionCodeOf`（上記「Android
     （APK / AAB）」参照）がプレリリースごとに別々の `versionCode` を割り当てるため該当する
     バージョンメタデータ制約が無く、テスターが署名済み APK を必要とするため。
     - **ビルドと添付。** GitHub Release に添付するのは APK のみで、
       `Keryx-<version>-android-universal.apk` として添付する — AAB は添付しない
       （本節冒頭の説明を参照）。代わりに AAB はビルド成果物として
       （`actions/upload-artifact`）アップロードされ、後述の独立ジョブ `publish-play` が
       それを取得する。
     - **開発者署名の `fdroid` APK。** `fdroid` flavor も同じ実行でビルドし、`github` の APK と同じ
       アプリ署名鍵で署名して `Keryx-<version>-android-fdroid.apk` として添付する。誰かがダウンロード
       するためのものではない: F-Droid が同じタグをビルドし、その結果が署名を除いてこの APK と一致
       すれば、こちらを公開する。これにより F-Droid のユーザーも他のチャネルと同じ署名になる（後述の
       「F-Droid への公開」参照）。アプリ内アップデートが選ぶのは `-android-universal.apk` だけなので、
       サイドロード版にこの APK が提示されることはない。
     - **R8 のマッピング。** `Keryx-<version>-android-universal-mapping.txt` と
       `Keryx-<version>-android-fdroid-mapping.txt` は上記2つの APK の R8 マッピングで、どちらの
       スタックトレースも retrace できるように添付する（上記「Android（APK / AAB）」参照）。F-Droid の
       ビルドは添付した `fdroid` APK と一致するので、F-Droid 版のトレースもこのマッピングで読める。どちらかの
       マッピングが無ければこのステップは失敗する。`play` の AAB は Play Console 用に自分のマッピングを含むので、
       そちらは添付しない。どちらの名前も `-android-universal.apk` で終わらないので、アプリ内アップデートが
       選ぶことはない。
   - `attach-fdroid-version` は独立したジョブで（`package-android` に依存し、その出力からバージョンを
     受け取る）、`fdroid-version.json`（`{"versionName":"<version>","versionCode":<n>}`。versionCode は
     `printAndroidVersionCodes` プローブ経由で `versionCodeOf` から取得）を添付する。F-Droid の更新
     チェッカーは、これを最新のリリースから読む —— 後述の「F-Droid への公開」を参照。これが無いと
     そのリリースは F-Droid に届かないので、失敗するとワークフロー全体が赤になる。ただし独立した
     ジョブなので、`package-android` にだけ依存する `publish-play` と `deploy-pages` は止めない。失敗
     したら、このジョブだけを再実行する（「Re-run failed jobs」）。`.apk` ではないので、アプリ内
     アップデートのアセット選択の対象にもならない。
   - `publish-play` は独立したジョブで（`package-android` に依存するため、そのジョブの AAB
     成果物ができてから初めて開始する）、その成果物をダウンロードして**Google Play へ公開する**
     （`.github/scripts/publish-play.sh`。Play Developer API の 1 つの edit の中で AAB を 1 回だけ
     アップロードし、設定された全トラックに割り当てる）。上記 Snap Store 公開と同じ仕組みで、後述の
     `PLAY_SERVICE_ACCOUNT_JSON` シークレットが設定されている場合のみ実行される。
     `package-android` 内のステップではなく独立ジョブにしてあるのは、Play への公開が失敗しても
     GitHub Release に既に添付済みの APK を道連れにしないためで、`package-snap` が
     `package-linux` から独立しているのと同じ理由。詳細なセットアップと公開先の各トラックは後述の
     「Google Play への公開」を参照。

   `deploy-pages`（ダウンロードページ更新用の Cloudflare Pages デプロイフックをトリガーする）は
   `package-macos` / `package-linux` / `package-windows` / `package-android` の完了を待つが、
   意図的に `package-snap` は待たない——Store 公開が多少遅れても、他のインストーラーが
   揃っていればページ更新は止めるべきではないため。

   Linux と Windows の `.zip` ファイルは `:composeApp:createDistributable` が出力する、インストーラ不要のアプリイメージを
   圧縮したものである。パッケージを経由せずに使いたいユーザー向け。macOS の `.zip` は公証済みのアプリそのもので、
   macOS アプリの自己更新もこれを使う。

**バージョンはタグを正とする**。`shared/build.gradle.kts` と `composeApp/build.gradle.kts`（どちらも同じ解決順）の `appVersion` は
`-PappVersion` > 環境変数 `APP_VERSION` > ファイル内のリテラル、の順に解決し、`BuildConfig.VERSION`
（About 画面表示・更新チェックで使用）を決める — プレリリース接尾辞を含む完全なタグそのもの。
`composeApp/build.gradle.kts` は別途、プレリリース接尾辞を除去した `appPackageVersion` を導出し、
これがすべてのネイティブターゲット向けの `packageVersion` を決める。jpackage のパッケージ用メタデータ
（CFBundleVersion・RPM の `%version`・MSI の `ProductVersion`）は数値のみの `MAJOR.MINOR.PATCH` でなければ
ならず、プレリリース接尾辞を含められないためである。プレリリースを伴わない通常のタグでは両者は一致するため、
何も変わらない。ローカルビルドは両方とも同じリテラル `"0.0.0"` にフォールバックする。jpackage が受け付けない
形式（`MAJOR.MINOR.PATCH[-<pre-release>]` 以外）のタグは、ワークフロー冒頭で明示的なメッセージとともに失敗させる。

macOS アプリは arm64 専用でビルドする（共有フレームワークに Intel 向けのスライスが無い）ため、成果物名に
アーキテクチャを含めている（将来 x86_64 版やユニバーサル版を併置できるようにするため）。

### macOS における 0.x バージョンとプレリリースタグ

> この節と後述の「署名・公証（Compose 版 macOS）」は、もうリリースしていない Compose 版 macOS ビルドの話。
> 手元と `ci.yml` の「Verify packaging (macOS)」ステップでは引き続きパッケージしており、その確認が Compose 版
> 自身のアプリ内アップデートを動く状態に保っている。

jpackage は macOS 向けの `--app-version` の先頭要素が `0` のものを受け付けない
（バージョンは 1 から始まるという CFBundleVersion の規則を強制するため）。しかも失敗するのは
DMG 生成ではなく **`createDistributable`** なので、そのままでは `0.x` は一切パッケージできない。
jpackage はパッケージ用バージョンが数値のみ（`MAJOR.MINOR.PATCH`）であることも要求するため、
`1.2.0-beta.1` のようなプレリリース接尾辞付きタグもそのままでは渡せない — 同じ制約は
他の 2 プラットフォームの RPM の `%version` フィールドと MSI の `ProductVersion` にも当てはまる。
jpackage に `--mac-app-version` のような別入力は無く、Compose プラグイン側の検証もどちらの
制約もカバーしていないため、設定で回避することはできない。

`composeApp/build.gradle.kts` は両方を `appPackageVersion`（前述の、プレリリース接尾辞を除いた
`appVersion`）で回避している。これが deb / rpm / msi 共通の `packageVersion` に渡り、macOS 専用の
派生値 `macOsPackageVersion` にもなる: `appPackageVersion` のメジャーが `0` のときは、macOS だけ
さらにプレースホルダ `1.0.0` でパッケージする（`macOS { packageVersion }` でのみ上書きする。
deb / rpm / msi は `0.x` を受け付けるので手を触れない）。メジャーが 1 以上の場合は素通しで何もしない。
パッケージされた `macOsPackageVersion` が実際の `appVersion` と食い違う場合 — 0.x のプレースホルダ、
プレリリース接尾辞の除去、あるいはその両方 — は常に、`createDistributable` の `doLast` で
`restoreMacOsShortVersion` が `CFBundleShortVersionString` を実バージョンに書き戻す。両者が
一致する場合（プレリリースを伴わない、メジャー 1 以上の通常のタグ）は何もしない。

jpackage が署名するのはこの `doLast` より**前**なので、書き戻しは ad-hoc の署名シールを無効化する。
そのため同じ `doLast` が続けてバンドルを**再署名**し（`resealMacOsBundle`:
`codesign --force --deep --preserve-metadata=entitlements,flags,runtime --sign -`）、
**再署名がハッシュ以外の署名特性を何も変えていないことを確認**し
（`macSignatureProperties` が `codesign -dv` の `flags=` と `hashes=13+N` を前後で比較する）、
最後に**検証**する（`verifyMacOsBundleSeal`: `codesign --verify --strict --deep`）。
どの段でも失敗すればビルドを失敗させる。

`--preserve-metadata` はこの中間の確認を通すためのもので、単なる保険ではなく必須である。
Compose Desktop はアプリイメージを自身の `default-entitlements.plist`（`allow-jit`、
`allow-unsigned-executable-memory`、`disable-library-validation`）**と** hardened runtime フラグの
両方で署名しており、これらは Apple Silicon 上で JVM が動作するために必要なものである。
`--options runtime` を手書きするとフラグは再現できるがエンタイトルメントが黙って落ち
（`hashes=13+7` が `13+3` になる）、`codesign --verify` は通るのに起動した瞬間に AMFI に
kill されるバンドルができる — シール自体は本当に有効なので、`verifyMacOsBundleSeal` だけでは
検出できない失敗である。よってメタデータの保持と前後比較のどちらも、シール検証と重複していない。検証は書き戻しの
有無にかかわらず macOS ビルドで常に走る。Windows / Linux には `.app` が存在しないので 3 段すべて
no-op。これは見た目の問題ではない: アプリ内アップデートは、ダウンロードしたバンドルを差し替える前に
まさにこの検証を実行する（[background-update.ja.md](background-update.ja.md) 参照）ため、これを
通れないアプリイメージはリリース ZIP を**アプリ内アップデータからは**インストール不能にする —
まったく同じ ZIP を手動でインストールする分には動き続ける。カーネルは起動時に `Info.plist` を
再ハッシュしないためである。そのため、ダウンロードした ZIP を手動でスモークテストしても壊れたシールは
捕まらない——捕まえられるのはビルド時の検証だけである。DMG はどちらにしても影響を受けない。
jpackage が DMG 作成時にアプリイメージのコピーを再署名するため、`binaries/main/app` から直接作る
ZIP 資産だけが壊れたシールを抱えうる。

`0.1.1` での結果: タグ・`BuildConfig.VERSION`（About 画面）・更新チェック・Finder の表示が
すべて `0.1.1` で揃う。プレースホルダ `1.0.0` が残るのは `CFBundleVersion` だけで、これは
UI に一切現れない内部的なビルド識別子。中間成果物は `Keryx-1.0.0.dmg` という名前になるが、
ワークフローの rename ステップがタグから最終的なアセット名を決めるため、添付されるファイルは
`Keryx-0.1.1-macos-arm64.dmg` になる。`1.2.0-beta.1` のようなプレリリースタグでも同じ分離が
数値メタデータに適用される: `BuildConfig.VERSION`・Finder の表示バージョン・リリースアセット名は
すべて `1.2.0-beta.1` になり、`CFBundleVersion` / RPM の `%version` / MSI の `ProductVersion` は
除去済みの `1.2.0` になる。

`DROPBOX_APP_KEY` / `GOOGLE_DRIVE_CLIENT_ID` / `GOOGLE_DRIVE_CLIENT_SECRET` / `ONEDRIVE_CLIENT_ID` は
**リポジトリの Secrets** に設定する。未設定でもビルドは成功するが、リリースされたアプリでは
該当するクラウド連携が完全に非表示になる（`CloudStorageAvailability` 参照）。

Snap Store への公開には、まずスナップ名を一度だけ登録し（`snapcraft register keryx`）、
`SNAPCRAFT_STORE_CREDENTIALS` をリポジトリの Secrets に設定する——値は単純なユーザー名/パスワード
ではなく、`snapcraft export-login`（`keryx` スナップに限定し、`package_access,package_push,
package_update,package_release` の ACL を指定）で生成したものを使う。上記のクラウド連携キー同様、
未設定でもビルドは失敗しない: 「Publish to Snap Store」ステップ自体がスキップされる
（`.snap` のビルドと GitHub Release への添付は行われる）ため、このシークレットを設定して初めて
実際の公開が始まる。

公開後に `password-manager-service` の auto-connect は申請しない——理由（Snapcraft の
レビュアーはこのインターフェースの auto-connect を原則却下する）と、その代わりに使っている
`LibSecretTokenStorage`／Secret portal 経路（申請が一切不要）は上記「Linux Snap パッケージ」
参照。

Android のリリース署名には、`ANDROID_RELEASE_KEYSTORE_BASE64`、`ANDROID_RELEASE_KEYSTORE_PASSWORD`、
`ANDROID_RELEASE_KEY_ALIAS`、`ANDROID_RELEASE_KEY_PASSWORD`、そして（任意 — 下記「アプリ署名鍵と
アップロード鍵」参照）`ANDROID_UPLOAD_KEYSTORE_BASE64`、`ANDROID_UPLOAD_KEYSTORE_PASSWORD`、
`ANDROID_UPLOAD_KEY_ALIAS`、`ANDROID_UPLOAD_KEY_PASSWORD` をリポジトリの Secrets に設定する。
どちらの keystore も Base64 エンコードした PKCS12/JKS ファイルであり、ワークフローが両方を
ビルド時に復元する。

**アプリ署名鍵を Google Play に登録する（一度きり）。** ローカルで keystore を生成し、Google Play
Console でアプリを作成する際に**既存のアプリ署名鍵**として登録する: Play Console は生の
JKS/PKCS12 ファイルをそのままでは受け付けず、まず Google の PEPK（Play Encrypt Private Key）
ツールで暗号化する必要がある
（`java -jar pepk.jar --keystore=<path> --alias=<alias> --output=<encrypted-file> --encryptionkey=<key-from-play-console>`。
Play App Signing の登録ページからダウンロードできる）。生成された暗号化ファイルをアップロードする。

**アプリ署名鍵とアップロード鍵の違い。** 登録した**アプリ署名鍵**で、Google は端末に届く前に
必ずすべての APK を再署名する — 一致していなければならないのはこの再署名後の ID であり、
そのアーティファクトがビルド時にどの鍵で署名されていたかではない。このプロジェクトはそれを
利用している: `githubRelease` の APK はアプリ署名鍵で直接署名する（sideload に必要な、端末が
最終的に目にする ID をそのまま持たせるため）。一方 `playRelease` の AAB は**別のアップロード鍵**
で署名する — 一度登録すると Play 自身の署名設定画面が「アップロード鍵の証明書」として表示する鍵で、
隣に並ぶ「アプリ署名鍵の証明書」とは別物である。Google はアプリ署名鍵をそのままアップロード鍵として
再利用することを明示的に許可している——*ローカルの*未公開ビルドに限れば、`ANDROID_UPLOAD_*` の
4つの値を設定しないだけでそうできる（`androidApp/build.gradle.kts` の `signingConfigs` 参照）が、
専用のアップロード鍵を登録するのは Google が推奨する追加の防御策であり、このプロジェクトは実際に
そちらを採用している。専用のアップロード鍵を Play Console に登録済みである以上、公開が絡む場面では
このフォールバックは選択肢にならない: Play は登録済みのアップロード鍵証明書（アップロード鍵を
一度も登録していなければアプリ署名鍵証明書）で署名された AAB しか受け付けず、それ以外は拒否する。
そのため、公開を行う2つのワークフローはこのフォールバックを許さず、下記のとおり専用鍵を必須と
する。

**公開を行う処理では、8つの署名 Secrets すべてが揃って初めて有効になる。** `release.yml` と
`publish-play.yml` はいずれも `-PandroidReleaseSigningRequired=true` を渡しており、これは
アプリ署名側の Secrets が未設定（または一部だけ設定）の場合に即座のビルド失敗へつなげる
（従来どおり）。アップロード鍵側については*一部だけ*設定されていても*完全に未設定*であっても
同様に失敗する——このプロジェクトは Play に専用のアップロード鍵を登録済みであり、それ以外の鍵
（アプリ署名鍵へのフォールバックを含む）で署名した `playRelease` の AAB は公開できる成果物では
なく、ローカルで使えるだけの成果物になってしまうため。いずれにせよこのワークフローは、未署名の
アーティファクトや半端な署名 ID のまま成功してはならない。このフラグを使わない通常のローカル
`./gradlew build`/`bundlePlayRelease` では、4つの `ANDROID_UPLOAD_*` は引き続き任意で、上記の
アプリ署名鍵へのフォールバックがそのまま働く。

**チャネル間で一致していなければならないのは Play が再署名する先の ID であり、ビルド時の鍵では
ない。** `androidApp/build.gradle.kts` の `signingConfigs` ブロック自体は flavor スコープではない
— `playRelease` だけを `androidComponents` の variant API 経由でアップロード鍵に向け直しており
（同ファイル参照）、`githubRelease` はアプリ署名鍵のままである。これにより両チャネルは
その場でのアップデートとして互換になる（そうでなければ `INSTALL_FAILED_UPDATE_INCOMPATIBLE`）:
GitHub の APK が既にインストールされている端末は、Play からのインストールも同じアプリ署名鍵から
来たものとして認識する — Play がそのように再署名しているからであり、AAB がアップロード時に
まったく別の鍵で署名されていたことは関係ない。

`ci.yml` の通常のビルドジョブは、ブランチへの push のたびに実行され何も公開しない都合上、意図的にこれらの
Secrets を受け取らない。AGP は成果物が実際に使われるかどうかに関わらず `assembleRelease` を
`:androidApp` のデフォルトの `build` タスクに組み込むが（`bundlePlayRelease` はどの集約
ライフサイクルタスクにも含まれておらず、だからこそ上記の `release.yml` は明示的に実行している）、
`androidApp/build.gradle.kts` の `signingConfigs` ブロックは、署名情報が一切設定されていない
状態を「未署名リリース」として扱う（ビルド失敗ではなく警告 — [setup.ja.md](setup.ja.md) の
「Android release signing keystore」参照）。`androidReleaseSigningRequired` を明示的に要求
しない限りこの経路に入るため、単なる `./gradlew build` は CI でもローカルでも keystore を
一切必要としない。成果物を実際に配布するワークフロー（`release.yml`、および後述の
`publish-play.yml`）だけが、この経路の代わりに即座の失敗を選んでいる。

### SwiftUI macOS アプリ（Developer ID・公証・Sparkle）

macOS のリリースはネイティブ SwiftUI アプリ（`appleApp/`）で、`package-macos` ジョブが
`Keryx-<version>-macos-arm64.{dmg,zip}` としてビルドする。これは Compose 版 macOS アプリを置き換えたもので、
Compose 版はもうリリースしない。インストール済みの Compose 版のアプリ内アップデートは同じ `.zip` を取得するため、
このアプリへ自分自身を置き換える（データは引き継がれない——[app-architecture.ja.md](app-architecture.ja.md) の
「Apple ネイティブアプリ（SwiftUI）」を参照）。

**Secrets が欠けているとリリースは失敗する。** ジョブはチェックアウトの直後に、下記の Secrets の名前を渡して
`.github/scripts/check-release-config.sh` を実行する。スクリプトは渡された Secrets がすべて設定済みで空でないことを
要求する（App Store のワークフローも自分の一覧を渡して呼ぶ——「App Store への公開」を参照）。1 つでも欠けていれば、
欠けているものの名前をエラーに出し、何もビルドせずにジョブが失敗する。このジョブを待つ `deploy-pages` も動かないため、macOS のパッケージが無いまま、
あるいは未署名のパッケージでリリースが出ることはない。

**初回のセットアップ。** developer.apple.com → Identifiers で、アプリの `works.merc.keryx` に加えて共有拡張の App ID
`works.merc.keryx.share` を登録し、両方で App Group `group.works.merc.keryx` を有効にする。そのうえで、Developer ID
Application 証明書を使う **Developer ID** の provisioning profile を 2 つの App ID それぞれに作り（どちらにも App Group を
含める）、下記の Secrets を設定する。共有拡張を含むコミットからリリースするには、これがすべて必要になる。拡張の App ID、
プロファイル、`APPLE_PROVISIONING_PROFILE_SHARE_EXTENSION` のどれかが無いと、ジョブはビルドの前に失敗する（App Store 用の
拡張のプロファイル 2 つは「App Store への公開」で用意する）。

| Secret | 内容 |
| --- | --- |
| `APPLE_DEVELOPER_ID_CERT_P12` | 秘密鍵つきの **Developer ID Application** 証明書を `.p12` で書き出して base64 にしたもの（`base64 -i certificate.p12`） |
| `APPLE_DEVELOPER_ID_CERT_PASSWORD` | `.p12` の書き出し時のパスワード |
| `APPLE_TEAM_ID` | 10 文字の Team ID |
| `APPLE_PROVISIONING_PROFILE` | `works.merc.keryx` 用の **Developer ID provisioning profile** を base64 にしたもの。`keychain-access-groups` エンタイトルメントは制限付きで、これを認可するプロファイルが無いと署名済みアプリは起動時に拒否される |
| `APPLE_PROVISIONING_PROFILE_SHARE_EXTENSION` | 共有拡張 `works.merc.keryx.share` 用の Developer ID provisioning profile を base64 にしたもの。2 つの App ID の両方で App Group `group.works.merc.keryx` を有効にし、両方のプロファイルにそれを含める |
| `APPLE_NOTARY_KEY` | `notarytool` が使う App Store Connect API キー（`AuthKey_<id>.p8`）の中身。登録の際に改行が失われていたり（スペースや CRLF が混ざっていたり）しても、ジョブが復元する。秘密鍵として読めない値は、ジョブがすぐに失敗し、その形（内容ではなく）を示す |
| `APPLE_NOTARY_KEY_ID` / `APPLE_NOTARY_ISSUER_ID` | そのキーの ID と Issuer ID |
| `SPARKLE_PRIVATE_KEY` | Sparkle の `generate_keys -x` で書き出したリリース用 EdDSA 秘密鍵。対になる公開鍵は `appleApp/Config/Shared.xcconfig` の `SPARKLE_PUBLIC_ED_KEY` |

`GOOGLE_DRIVE_APPLE_CLIENT_ID` は任意（無いとビルドは Google Drive を隠し、ジョブが警告する——前述の
「Apple (macOS / iOS)」参照）。`DROPBOX_APP_KEY` と `ONEDRIVE_CLIENT_ID` は他のビルドと同じ Secrets を使う。

設定が揃うと、ジョブは次を行う（スクリプトは `.github/scripts/` にあり、認証情報を除けば手元でも実行できる）:

1. 証明書を使い捨てのキーチェーンに取り込み、アプリと共有拡張のプロファイルと公証用キーをランナーの一時ディレクトリに書く
   （どれも最後に削除する）。スクリプトはそれぞれのプロファイルを Xcode の provisioning profile ディレクトリにも
   （`<uuid>.provisionprofile` として）入れ、終了時に削除する（同じものが元からあった場合は残す）。公証用キーは、
   base64 の本体から組み立て直し（`prepare-api-key.sh`）、秘密鍵として読めることを確認する。
2. `package-macos-swiftui.sh` を実行する。まず Apple の公証サービスに提出履歴を問い合わせる——読み取りだけの呼び出しで、
   キー、Key ID、Issuer ID のどれかが誤っていると、ビルドの後ではなく数秒で失敗する。そのあと、Xcode でアプリを archive・export し（Release、arm64 のみ——共有フレームワークに
   Intel スライスが無いため）、署名（Hardened Runtime、Team ID、Sparkle の補助ツール）を検証し、アプリを公証して staple し、
   staple 済みのアプリから `.zip` を作る——安定版のタグでは、署名・公証・staple 済みの `.dmg` も作る。公証のログは成功時
   にも出力する（早めに直すべき警告が載るため）。署名設定は、生成する gitignore 済みの `appleApp/Local.xcconfig` 経由で
   Xcode に渡す（Swift パッケージのターゲットに波及させないため）。開発者自身の同名ファイルがあると、スクリプトは
   実行を拒否する。Sparkle の入れ子の補助ツールは、Sparkle の推奨どおり export 時に Xcode が再署名する。署名時に
   `codesign --deep` を付けないこと。ジョブは `xcode-27` のランナーで動き、そこに入っている最新の正式版
   Xcode を `select-xcode.sh` が選ぶ（「SwiftUI アプリ（`appleApp/`）のビルド」の「CI」にある「リリースをビルドする Xcode」を参照）。
3. `generate-appcast.sh` を実行する: Sparkle の `generate_appcast` が `SPARKLE_PRIVATE_KEY` で `.zip` に署名し、
   `appcast.xml` を書く。
4. `.zip`・`.dmg`・`appcast.xml` を添付する——ここまでがすべて成功した場合にだけ動く最後のステップで。

**バージョン。** `CFBundleShortVersionString` はタグの版（`0.1.0`、`0.1.0-beta.1`）、`CFBundleVersion` はワークフローの
実行番号。Sparkle は後者で新旧を判断するため、増え続けてさえいればよい。

**appcast** の項目は 1 つだけ: このリリースの `.zip` を、その GitHub Release のダウンロード URL で指す。アプリは
`releases/latest/download/appcast.xml`（`SUFeedURL`）から読む。GitHub の「latest」はプレリリースを指さないので、
利用者に届くのは安定版だけだが、プレリリースにもファイルは付けて、パイプラインの動作確認に使う。過去のリリース分は
引き継がず、差分更新もチャンネルも作らない。`SPARKLE_PRIVATE_KEY` がアプリに埋め込んだ `SUPublicEDKey` と対応しないと、
`generate_appcast` は（警告を出して）署名を付けない——全クライアントがその更新を拒否することになる——ので、
`generate-appcast.sh` はその場合に失敗する。**秘密鍵を失うと、インストール済みのアプリを一切更新できなくなる**ので、
GitHub 以外にバックアップを持つこと。`SPARKLE_PUBLIC_ED_KEY` は Release ビルドにだけ設定しているので、開発者の
Debug 実行がフィードを見に行くことはない。

**最初は手元でリハーサルする。** GitHub で Release を公開すると、全プラットフォームのジョブ（Play へのアップロード、
Snap Store、`deploy-pages` など）が動く。そのため、GitHub での初回の実行より前に、署名と公証を Mac の手元で確認する。
パッケージング用のスクリプトは、同じ入力で手作業でも実行できる:

- 新しい clone で実行する: 開発者自身の `appleApp/Local.xcconfig` があると、スクリプトは実行を拒否する。ビルドに OAuth の
  クライアント ID が入るよう、`local.properties` をクローンにコピーする。
- `.p12` を使い捨てのキーチェーンに取り込み、検索リストに追加する（終わったら検索リストを元に戻し、キーチェーンを削除する）。
- スクリプトの入力（`package-macos-swiftui.sh` の冒頭に一覧がある）を環境変数で渡す。キーチェーンに Developer ID
  Application 証明書が複数あるとき（開発者のログインキーチェーンには、古い証明書が残っていることが多い）は、
  `SIGNING_IDENTITY` に、署名に使う証明書の SHA-1 を指定する。指定しないと、汎用の名前では曖昧になる。
- アプリは実際に Apple の公証サービスへ送られるが、何も公開されない。

**新しい Apple アカウントの最初の公証は、時間がかかることがある。** 最初の送信は、以降の送信よりずっと長く
`In Progress` のままになることがあり（以降の送信はたいてい数分で終わる）、下記の既定の 30 分を超えることもある。手作業で実行するときは
`NOTARY_TIMEOUT`（既定は `30m`）で待ち時間を延ばせる。時間切れのときはスクリプトが送信 ID を表示するので、
`xcrun notarytool wait <id>`（同じ認証情報で）で待ってから、もう一度実行する。ワークフローは `NOTARY_TIMEOUT` を
渡さないため、そこでは各送信（アプリ、安定版では続けて DMG）の待ち時間は最大 30 分で、これより遅い最初の送信は
ジョブを失敗させる——だから先にリハーサルで済ませておくのがよい。

**証明書まわりの注意点:**

- Developer ID Application 証明書は **G2 Sub-CA** から発行する。古い認証局は 2027-02-01 に失効し、そこから発行された
  証明書も同時に期限を迎える（Apple の「Replace Developer ID certificates」のヘルプページを参照）。どちらから
  発行されたかは、Keychain Access で証明書を開いて発行元（Issuer）を確認する。期限だけでは確定できない。
- `.p12` には、証明書とその**秘密鍵**の両方が入っている必要がある。使い捨てのキーチェーンに取り込んで、
  `security find-identity -v -p codesigning <keychain>` に出てくれば、署名に使える。
- それぞれの provisioning profile（アプリ用と共有拡張用）に入っている証明書は、`.p12` の証明書と同じものでなければ
  ならない（SHA-1 で比較できる）。
- `.p12` のパスワードは、短い（せいぜい数十文字の）ASCII の英数字にするのがよい。非常に長いパスワードでは、
  原因不明のまま失敗することがある。証明書を取り込めない・署名できないときは、ほかを疑う前に短いパスワードで書き出し直す。

**GitHub での初回の実行。** 最後に、`-alpha` のプレリリースのタグを切る。ワークフロー全体が動く（Play の internal/alpha への
アップロードと Snap の `edge` チャンネルも含む）が、プレリリースでは DMG は作られず、GitHub の「latest」も前の
安定版のままである。`package-macos` のログを読み、そのあと更新を端から端まで確認する: 生成した
`appcast.xml` にビルドの `SUFeedURL` を向けて、古いビルドから更新する。（`-beta` / `-rc` のタグは
Play のオープンテストのトラックにも公開されるので、先に Play Console でオープンテストを設定しておく
こと — 「Google Play への公開」参照。）

### GitHub Release のフラグ

GitHub Release を**プレリリースとしてマークするのは、タグに SemVer のプレリリース接尾辞が付いて
いるときだけ**（`v1.2.0-beta.1`、`v0.19.0-alpha.1`）。接尾辞の無いタグは、**メジャーが `0` の間でも**
正式リリースにする: SemVer の `0.y.z` は「API が不安定」という意味で「ビルドが未完成」という意味では
なく、GitHub はこのフラグを「本番向けに準備できていない」ことの表示と定義している。0.x の有名な
プロジェクト（uv、Ruff、Hugo、Neovim）も、接尾辞の無い 0.x を同じように公開し、フラグは
`-rc` / `-beta` / nightly にだけ使っている。`release-notes` スキルも、そのように「新規リリース」の
URL を組み立てる。

このフラグは単なる表示ではなく、次のものを決める:

- **Snap Store のチャンネル**（プレリリースは `edge`、それ以外は `stable`）。前述のとおり。
- **Play のトラック**に製品版を含めるかどうか: プレリリースのラベルが無いリリースが製品版に出るのは、
  フラグがオフのときだけ。後述の「Google Play への公開」のとおり。
- GitHub が **「Latest」** と呼ぶリリース: `releases/latest`（API と `…/releases/latest/download/…`）
  は、プレリリースでもドラフトでもない最新のリリース。F-Droid の更新チェックはそこから
  `fdroid-version.json` を読む（後述の「F-Droid への公開」参照）ので、プレリリースしか無いと 404
  になる。
- アプリ内アップデートの候補: 0.x のビルドはリリース一覧を見て、接尾辞の無いリリースはフラグに
  関係なく対象にする。1.x のビルドは `releases/latest` を使う。

新しい系列が出たあとで古い系列の保守リリースを公開するとき（1.0 のあとの 0.x の修正など）は、
**「Set as the latest release」のチェックを外す**こと。外さないと「Latest」、ひいては F-Droid が
古い系列を指し、F-Droid の版が逆行してしまう。Google Play では、要求したトラックのうち、新しい
系列のビルド（または同じかそれより大きい `versionCode`）をすでに持つものはそのままにする。そのため、
新しい系列が全トラックに届いていれば、公開はどのトラックも変えず、警告付きでジョブが成功する。
新しい系列が届いていないトラックには保守ビルドが公開される。たとえば、新しいリリースを
`PLAY_SERVICE_ACCOUNT_JSON` が未設定のときに切った場合、その公開が失敗した場合、プレリリース
だったので製品版に出なかった場合である（「Google Play への公開」の versionCode のガード参照）。

### Google Play への公開

**Google Cloud / Play Console 側の初回セットアップ**。このプロジェクトの Play Console 掲載
（`works.merc.keryx`）を管理する人が一度だけ行う:

1. Google Cloud プロジェクトで Google Play Android Developer API を有効化する
   （`console.cloud.google.com` → API とサービス → ライブラリ → 「Google Play Android Developer
   API」）。
2. 同じプロジェクトにサービスアカウントを作成する（IAM と管理 → サービスアカウント）。GCP 側の
   ロールは一切不要 — 権限は次の手順で Play Console 側から個別に付与する。JSON 形式の鍵を
   生成し（鍵タブ → 鍵を追加 → JSON）、そのファイルを保管する。
3. Play Console → ユーザーと権限 → 新しいユーザーを招待 で、サービスアカウントのメール
   アドレスを追加し、「アプリの権限」タブでこのアプリ 1 つを追加して
   **「テスト版トラックとしてのアプリのリリース」**と
   **「製品版としてのリリース、デバイスの除外、Play App Signing の使用」**の権限を付与する
   （アカウント単位の権限は付けない）。
4. JSON 鍵ファイルの内容全体を `PLAY_SERVICE_ACCOUNT_JSON` としてリポジトリの Secrets に設定
   する。`release.yml` と `publish-play.yml` の両方がこれを読む。`release.yml` 側の公開ステップは
   このシークレットが未設定の間はスキップされ続ける — 上記 `SNAPCRAFT_STORE_CREDENTIALS` と同じ
   skip-if-unconfigured のパターン。
5. 最初の自動公開より前に、Play Console の UI から**手動で**一度 AAB をアップロードしておく。
   Play Developer API は、そのパッケージに対して一度もリリースが存在しない状態への公開を拒否
   することがある（上記のトラック単位のアクセス権限とは別の precondition failure）ため、アプリの
   最初のリリースだけは手動で作成する必要がある。

**トラックの定数。** `.github/scripts/play-tracks.sh resolve` が、タグのプレリリースのラベルと
GitHub Release のプレリリースのフラグから、固定された 3 つの Play Developer API のトラック ID の
カンマ区切りリスト（`PLAY_TRACKS_ALPHA` / `_BETA` / `_STABLE`）のうち 1 つを選び、`release.yml` の
「Resolve Play track」ステップがそれを呼ぶ（`alpha` は Play Console のクローズドテスト、`beta` は
オープンテストを指す API 上の ID — `closed` という ID 自体は存在しない。`publish-play.yml` 自身の
`tracks` 入力参照）。`test-play-tracks.sh` は、この表と同じ期待値をテスト自身に直書きして確かめる
— 両方を一緒に変えること:

| タグ | プレリリースのフラグ | トラック |
| --- | --- | --- |
| `-alpha` / `-alpha.N` | どちらでも | `PLAY_TRACKS_ALPHA` = `internal,alpha` |
| `-beta` / `-beta.N`、`-rc` / `-rc.N` | どちらでも | `PLAY_TRACKS_BETA` = `internal,alpha,beta` |
| ラベルなし | オン | `PLAY_TRACKS_ALPHA` = `internal,alpha` |
| ラベルなし | オフ | `PLAY_TRACKS_STABLE` = `internal,alpha,production` |
| それ以外のラベル | — | ステップが失敗する（そのようなタグは `versionCodeOf` が既に拒否する） |

- `versionCodeOf` はラベルを alpha < beta < rc < ラベルなし の順に並べるので、ラベルが進むにつれて
  各トラックは前にしか進まない。
- ベータ版やリリース候補も内部テストとクローズドテストに出す。クローズドテストのテスターは、
  オープンテストにも参加しない限り `beta` トラックを受け取らないため。
- 安定版は `beta` に出さない。オープンテストのテスターは製品版のリリースも受け取るうえ、設定されて
  いないオープンテストへ公開すると edit 全体が失敗するため。**最初の `-beta` / `-rc` タグより前に、
  Play Console でオープンテスト（国 / 地域とテスターの参加方法）を設定しておくこと。**
- フラグとラベルが食い違うときは、`package-snap` のチャンネル選択と同じく狭い方を選ぶ。製品版の
  リリースは停止はできても取り消せないため。
- 安定版は段階的公開ではなく、全ユーザーに一度に公開する（`status: "completed"`）。
- どの公開も `CANCEL_IN_REVIEW_AND_SUBMIT` で commit する（後述）ので、製品版のリリースが審査中に
  何かを公開すると、その審査は取り消されて新しい変更と一緒に送り直され、審査が最初からやり直しに
  なる。待っている製品版の審査が進行中の間は、GitHub Release を出すのを控えること。

Play は一度見た `versionCode` の再アップロードを拒否するため、1 つのビルドを複数トラックへ公開する
のにトラックごとにアップロードすることはできない。そこで `.github/scripts/publish-play.sh` は
Play Developer API の edit を 1 つだけ開き、AAB を 1 回アップロードし、指定された全トラックの
リリースをその `versionCode` に向けて（`edits.tracks.update`）から、最後に commit する。途中の
どこかで失敗すれば edit は commit されずに削除されるので、公開に失敗しても片方のトラックだけが
更新された状態にはならない。commit には `changesInReviewBehavior=CANCEL_IN_REVIEW_AND_SUBMIT` を
明示的に渡す。審査中の古いリリースを新しいビルドで置き換えるのが意図した挙動であり、
`ERROR_IF_IN_REVIEW` にするとその審査が終わるまで自動公開が失敗してしまうためである。
スクリプトは third-party action を使わず `curl`/`jq`/`openssl` で API を直接呼び（サービスアカウントの OAuth JWT も自前で署名する）、リクエストを送る前に各トラック ID を
検証する。

スクリプトはトラックを古いビルドに戻さない。何かを割り当てる前に、同じ edit の中で全トラックを
読み（`edits.tracks.list`）、この `versionCode` かそれより大きいものを既に持つトラックは、
リリースの状態を問わず警告を出してスキップする。そうしないと、古いビルドが新しいビルドの後から
届くことがある — 2 つのリリースの実行が逆の順に終わる場合、まだ公開されていない古いタグで
`publish-play.yml` を再実行した場合、あるいは新しいプレリリース（`v0.32.0-beta.1`）が共通のテスト
トラックに出た後に安定版の修正版（例えば `v0.31.1`）を切った場合である。edit の中で読むので、
このチェックに競合はない。そのアプリの別の edit が commit されるか、同じサービスアカウントで新しい
edit が開かれると、この edit は無効になり、読んだ内容に基づいて動く代わりに commit が失敗する。
この 2 つの挙動は Play Developer API の [Concurrency considerations](https://developers.google.com/android-publisher/concurrency-considerations) に記載されている:
あるアプリで最初に commit された edit がそのアプリのほかの edit をすべて無効にし、新しい edit を
作ると同じユーザーがそのアプリで開いていたそれまでの edit が無効になる。指定された全トラックが
スキップになった場合は何も公開せず、警告を出したうえでジョブは成功する。新しいリリースが
`completed` で、Play がトラック全体に配信しているなら、それが正しい結果である。ただしガードは
リリースの状態を問わず数える。`draft` や `halted` の新しいリリースでもスキップになり、そのとき Play は
古いビルドを配信し続ける。また、`inProgress` の段階的な公開は公開割合のユーザーにしか届かず、残りの
ユーザーは公開割合を広げるか完了するまで、どちらのビルドも受け取らない。スキップを公開済みとみなす
前に、Play Console でそのトラックのリリースの状態を、`inProgress` ならその公開割合も確かめること。
いずれの場合も、公開したトラックと
スキップしたトラックがジョブのサマリーに一覧で出るので、製品版のトラックがスキップされたことは
ログを読まなくても分かる。公開済みのタグを再実行すると、Play は一度見た `versionCode` を拒否する
ので（前述）、それより前のアップロードの段階で失敗する。この失敗は、そのビルドがすでに公開済みで
あることを示すだけである。

**`publish-play.yml`** は同じ公開処理を手動 `workflow_dispatch` で実行できる逃げ道で、既存の
GitHub Release の `tag` と公開先の `tracks`（カンマ区切り、既定値 `internal,alpha`）を指定する —
上記の定数とは別のトラックの組み合わせへ公開したい場合や、GitHub Release を切り直さずに（切り直すと
タグが変わり、`versionCode` も変わってしまう）失敗した公開をやり直したい場合に使う。使うのは同じ
`publish-play.sh` で、`tag` ではなくワークフロー自身の ref から取得するため、スクリプトが存在する
前に切られたタグでも動く。既に公開済みの何かを
再利用するのではなく、指定タグから AAB を毎回ビルドし直す — タグからは常に同じ `versionCode` と
署名結果が再現され、また `release.yml` は AAB を GitHub Release に添付しないため再利用する
ものが無い。既に Play が見た `versionCode` を別のトラックへ**昇格**させることは、どちらのワークフローも
行わない——どちらも新しくビルドした AAB をアップロードするだけである。Play Developer API 自体は
昇格に対応している（`edits.tracks.update` は別トラックのリリースにアップロード済みの `versionCode` を
指定できる）が、どちらのワークフローもそれを実装していないため、既存リリースをトラック間で移動させるのは
Play Console の UI 操作（または自前の API 呼び出し）になる。

**リリースノート（「最新の変更内容」）は GitHub Release の本文から生成する**。Play のプレーン
テキスト・ロケールごと500文字制限に合わせて整形する（見出しと太字の項目タイトルは残し、リンク・
説明文・自動生成のヘッダー/フッター行は除去する）。このプロジェクトのリリースノートは英語のみ
なので、`whatsnew-en-US` と `whatsnew-ja-JP` の両方に同じ英語テキストを書き込む — `ja-JP` を
省略すると、そのロケールが最後に持っていたテキストを Play が黙って引き継いでしまい、同一言語の
重複よりも誤解を招く。翻訳版が欲しくなった場合は、公開後に Play Console 上で該当リリースのノートを
直接編集すればよい。どちらのワークフローも、公開済みのリリースには一切手を触れない。

### App Store への公開

iOS アプリと Mac App Store ビルドは、`.github/workflows/publish-app-store.yml` を手動で実行して App Store の審査に出す
（Actions → "Publish to the App Store" → Run workflow）。1 回の実行で片方だけでも両方でも選べ、選んだプラットフォームごとに
別のジョブが並列にビルドと提出を行う。`release.yml` は App Store には何もしない。

**GitHub Release が先。** App Store の審査には 1 週間以上かかることがあるので、待つのはそのストアだけにする:

1. いつもどおり GitHub Release `v<version>` を公開する。ほかのプラットフォームは `release.yml` が出す。
2. `version` にそのバージョンを指定してワークフローを実行する。`ref` を空のままにすると、tag `v<version>` を
   ビルドする。tag がまだなければ、何もビルドしないうちに止まる。
3. 承認されたら、`release` が `automatic`（既定）ならそのまま公開される。`manual` なら App Store Connect で
   公開する。

`version` は x.y.z で指定する。App Store のバージョンにはプレリリースの接尾辞を付けられないため、プレリリースは
提出しない。実行を始めるブランチ（"Use workflow from"。ワークフローとそのスクリプトはここから取る）と `ref` の
どちらも、バージョンブランチ（`v0` など）上になければならない: ビルドは署名用の証明書と App Manager キーがある
環境で動くため、フィーチャーブランチやプルリクエストから始めた実行や、それらをビルドしようとする実行は、
何もビルドしないうちに拒否する。

審査待ち、審査中、または承認済みで未公開のバージョンがある間は、App Store Connect はそのプラットフォームのほかの
バージョンを受け付けないので、次のバージョンはそのバージョンが公開されるまで待つ。もう一方のプラットフォームは止まらない: 両方を選んだ実行では、止められた側のジョブだけが何もビルドしないうちに失敗し、
もう一方はそのまま続く。
GitHub Release はそのあいだも先に進めてよく、そのプラットフォームは今のバージョンが出てから最新のものに追いつく。

入力:

| 入力 | 意味 |
| --- | --- |
| `version` | App Store のバージョン（x.y.z）。`ref` が空のときにビルドする tag の名前にもなる |
| `ios` | オン（既定）: iOS / iPadOS アプリを公開する |
| `macos` | オン（既定）: Mac App Store ビルドを公開する。iOS だけを出すときと、Mac App Store 版より前の tag を出すとき（そうした tag は何もビルドしないうちに拒否される）はオフにする。`ios` と `macos` の少なくとも一方をオンにすること。両方オンなら 2 つは並列に動き、一方が失敗してももう一方は止まらない |
| `submit` | オン（既定）: 審査に提出する。オフ: ビルドのアップロードと関連付けだけを行い、提出は App Store Connect で行う |
| `release` | `automatic`（既定）: 承認され次第、App Store Connect がバージョンを公開する。`manual`: App Store Connect で公開するまで待つ |
| `ref` | ビルドするブランチ、tag、またはコミット。バージョンブランチ上にあること。空（既定）なら tag `v<version>` をビルドする |

Actions の実行一覧には、入力に応じた名前で各実行が表示される: バージョン、プラットフォーム、指定したときは `ref`、
`submit` がオフなら "upload only"（例: `App Store 1.2.0: iOS, macOS`）。

最初の 1 回は `submit` をオフ、`release` を `manual` にして実行すること: ビルド、アップロード、App Store Connect の
API 呼び出しを確かめる方法は本番の実行しかない。`submit` がオフなら誤りがあっても審査の手前で止まり、`manual` なら
承認されたビルドも App Store Connect で公開するまで出ない。App Store Connect でバージョンとそのビルドを確認してから、
そこで提出する。`ref` を `v0` にすれば、GitHub Release を作る前にこのリハーサルができる。ただし、そうして作った
ビルドはリリースタグからのビルドではないので提出しないこと。GitHub Release を公開したら、`ref` を空、`submit` を
オフ、`release` は `manual` のままにしてもう一度実行し（実行のたびにバージョンのリリース方法が上書きされる）、
そのビルドを確認してから提出する。

**1 回の実行で行うこと**（スクリプトは `.github/scripts/` にあり、`ref` ではなくワークフロー自身の ref から取る）:

1. `ref` のコードを一切実行しない最初のジョブが、`ref` がバージョンブランチ上にあること（`ref` が空なら
   tag `v<version>` があること）を確認し、そのコミットに対する GitHub のリリースノートを生成する（後述の
   「新機能」に使う）。`macos` を選んだときは `ref` に `KeryxMacAppStore` ターゲットがあることも確認し、Mac App Store 版より
   前の tag は何もビルドしないうちに拒否する。ビルドするジョブは、そのコミットをそのままチェックアウトする。
2. 下記の Secrets がすべて設定されているかを確認し（`check-release-config.sh`）、証明書を使い捨てのキーチェーンに
   取り込み、アプリと共有拡張のプロファイルと API キーをランナーの一時ディレクトリに書く（どれも最後に削除する）。
3. `app-store-connect.sh next-build-number` がビルド番号を決める: そのプラットフォームについて App Store Connect に
   ある、全バージョンを通して最大のビルド番号に 1 を足したもの（ワークフローの実行番号はワークフローごとに 1 から
   数え直すため使わない）。そのバージョンだけでなく全バージョンを見るのは、macOS ではバージョンにかかわらず、それまでに
   アップロードしたどのビルドよりも大きいビルド番号が必要なため（iOS はバージョン内で大きければよいが、この決め方も
   受け付ける）。
   API キーが拒否された場合や、審査中のバージョンまたは承認済みで未公開のバージョンがある場合（そのあいだ
   App Store Connect はほかのバージョンを受け付けない）も、ビルドの前にここで即座に失敗する。
4. `package-ios-app-store.sh` が手動署名でアプリを archive・export し（Release、`generic/platform=iOS`、
   `MARKETING_VERSION`/`CURRENT_PROJECT_VERSION` は入力から設定）、export したアプリを
   `verify-store-requirements.sh` と署名（Team ID、Apple Distribution）で確認し、`altool --validate-app` を
   実行してからアップロードする。Mac App Store ビルドでは `package-mac-app-store.sh` が `KeryxMacAppStore` スキームと
   `generic/platform=macOS` で同じことを行う: export するのはインストーラ証明書で署名した `.pkg` なので、その署名を確認し、
   パッケージ内のアプリを `--mac-app-store` 付きで確認し、さらにサンドボックスが有効で temporary-exception の
   エンタイトルメントがないことも確認する。
5. `app-store-connect.sh submit` が、App Store Connect でのビルドの処理が終わるのを待ち（最長 45 分）、その
   プラットフォームの App Store バージョンをそのビルドに向ける: `version` という名前のバージョンが編集可能ならそれを、なければ
   編集可能な唯一のバージョン（App Store Connect では 1 つしか持てない）を `version` に改名して、それもなければ
   新しく作って使う。それまで関連付けられていたビルドは置き換わる。「新機能」は、すでに公開したバージョンが
   ある場合にだけ入れる（App Store Connect では、アプリの最初のバージョンにこの欄がない）。文面は最初のジョブが
   生成したリリースノートを Play のリリースノートと同じ形に整えたもので、すべてのローカライズに
   英語のまま書く。`submit` がオンなら、続けてバージョンを審査の提出物に加えて提出する。
6. バージョン、ビルド番号、ビルドしたコミットをジョブサマリーに書く。

同じバージョンで何度実行してもよい。実行のたびに新しいビルド番号でアップロードし、関連付けたビルドを置き換える。

**却下されたとき:**

- メタデータだけの問題（説明文、スクリーンショット、審査メモ）: App Store Connect で直してそこから再提出する。
  新しいビルドは要らない。
- コードの修正が必要な場合: `v0` で直し、すべてのプラットフォーム向けに次のパッチリリースとして公開して（tag の
  中身をどこでも同じにするため）、そのバージョンでワークフローを実行する。却下された App Store のバージョンは、
  ワークフローがその番号に改名する。App Store Connect が提出物を「未解決の問題」の状態にしている場合、その提出物に
  このバージョンがすでに入っていれば再提出する。入っていなければ、先に App Store Connect でその項目を解決するか
  取り除くよう求めて止まる（その状態の提出物には新しい項目を加えられない）。

**初回のセットアップ:**

1. App Store Connect → ユーザとアクセス → 統合 → App Store Connect API で、**App Manager** 権限のチームキーを作り
   （審査への提出に必要。Developer では足りない）、`.p8` をダウンロードする。公証用のキーとは分けておくと、
   どちらか一方だけを取り消せる。
2. Xcode → Settings → Accounts → Manage Certificates → + → **Apple Distribution** で証明書を作り、秘密鍵ごと
   `.p12` に書き出す。Xcode の自動署名が使うクラウド管理の証明書は書き出せない。
3. developer.apple.com → Profiles で、その証明書を使う `works.merc.keryx` 向けの iOS **App Store Connect** 配布用
   プロファイルを作り（例: "Keryx iOS App Store"。スクリプトが名前に受け付けるのは英数字、空白、`.`、`_`、`-`）、
   `.mobileprovision` をダウンロードする。共有拡張の App ID `works.merc.keryx.share` 向けにも同じように作る。2 つの App ID の
   両方で App Group `group.works.merc.keryx` を有効にしておくこと（上の Developer ID の「初回のセットアップ」を参照）。
4. Mac App Store 向けには、**Mac Installer Distribution** 証明書も同じ手順で作って `.p12` に書き出し、Apple Distribution
   証明書を使う `works.merc.keryx` 向けの **Mac App Store Connect** 配布用プロファイルも作る（名前の規則は同じ。
   `.provisionprofile` をダウンロードする）。`works.merc.keryx.share` 向けにももう 1 つ作る。Apple Distribution 証明書と API キーは iOS と共用する。
   App Store Connect のアプリに macOS を先に追加しておくこと。追加するとユニバーサル購入になり、macOS だけを外せなくなる。
5. リポジトリの Secrets を設定する:

| Secret | 内容 |
| --- | --- |
| `APPLE_DISTRIBUTION_CERT_P12` | Apple Distribution 証明書（秘密鍵つき）の `.p12` を base64 にしたもの（`base64 -i certificate.p12`） |
| `APPLE_DISTRIBUTION_CERT_PASSWORD` | `.p12` を書き出したときのパスワード |
| `APPLE_APP_STORE_PROVISIONING_PROFILE` | iOS の App Store Connect 配布用プロファイルを base64 にしたもの |
| `APPLE_MAC_APP_STORE_PROVISIONING_PROFILE` | Mac の App Store Connect 配布用プロファイルを base64 にしたもの（`macos` のみ） |
| `APPLE_APP_STORE_PROVISIONING_PROFILE_SHARE_EXTENSION` / `APPLE_MAC_APP_STORE_PROVISIONING_PROFILE_SHARE_EXTENSION` | 共有拡張 `works.merc.keryx.share` 用の同じ 2 つのプロファイル（後者は `macos` のみ）。Developer ID ビルドと同じく、2 つの App ID が App Group `group.works.merc.keryx` を持つ |
| `APPLE_MAC_INSTALLER_CERT_P12` | Mac Installer Distribution 証明書（秘密鍵つき）の `.p12` を base64 にしたもの（`macos` のみ） |
| `APPLE_MAC_INSTALLER_CERT_PASSWORD` | その `.p12` を書き出したときのパスワード（`macos` のみ） |
| `APP_STORE_CONNECT_KEY` | App Manager キーの `AuthKey_<id>.p8` のテキスト（`APPLE_NOTARY_KEY` と同じく、崩れた改行は復元する） |
| `APP_STORE_CONNECT_KEY_ID` | そのキーの ID |

ほかに `APPLE_TEAM_ID`、`APPLE_NOTARY_ISSUER_ID`（Issuer ID はチームのどのキーでも同じなので、公証用キーのものを
そのまま使う）、Apple ビルドの OAuth の Secrets（`DROPBOX_APP_KEY`、`ONEDRIVE_CLIENT_ID`、
`GOOGLE_DRIVE_APPLE_CLIENT_ID`）を読む。macOS のリリースと違い、ここでは 3 つの OAuth の Secrets がすべて必須である:
1 つでも欠けたビルドはそのプロバイダーを隠してしまい、掲載文や審査メモと食い違うため。

`contents: write` を持つのは最初のジョブだけである（GitHub の generate-notes API に必要なため）。アプリをビルドし、
Apple の認証情報を持つジョブは読み取りしかできない。

ブランチの検査は、マージ前のコードを誤ってビルド・署名しないためのもので、強制ではない。検査を取り除いた
ワークフローを持つブランチから始めれば検査も飛ばされるうえ、リポジトリの Secrets は、書き込み権限を持つ人が push した
どのワークフローからでも読める。署名素材に届く経路を本当に制限するには、上記の Secrets を、デプロイ可能なブランチを
バージョンブランチに限った GitHub の environment に移し、`publish` ジョブの `environment:` にその environment を指定する。

ビルドには、`release.yml` と同じく `xcode-27` のランナーにある最新の正式版 Xcode を使う（「SwiftUI アプリ
（`appleApp/`）のビルド」の「リリースをビルドする Xcode」を参照）。`submit` は既定でオンなので、そのまま
実行すると SDK を確かめる前に提出される。`submit` をオフにして実行し、実行結果の注記かジョブのサマリーに
出る Xcode と iOS SDK を確認してから（iPhone Duo のバッジには iOS 27.1 SDK 以降が必要）、確認したビルドのまま
App Store Connect でそのバージョンを提出する。`submit` をオンにして再実行しないこと: 再実行すると新しいビルドが
アップロードされ、そのビルドは別の Xcode でビルドされることがある。

### F-Droid への公開

F-Droid は `fdroid` flavor をソースから自分でビルドする。そのうえで、`release.yml` がリリースに添付する
開発者署名の `Keryx-<version>-android-fdroid.apk` と自分のビルドを比べ、署名以外がまったく同じときに
限って、開発者署名のものを公開する（レシピの `Binaries` と `AllowedAPKSigningKeys`）。これにより
F-Droid でのインストールも GitHub 版・Play 版と同じ署名になり、再インストールせずにチャネルを
乗り換えられる。一致しないリリースについては、F-Droid 署名のビルドを代わりに出すのではなく、何も
公開しない。このリポジトリが用意するもの:

- `fastlane/metadata/android/{en-US,ja-JP}/` — F-Droid がタグ付きコミットから読むストア掲載情報
  （[`fastlane/README.md`](../fastlane/README.md) 参照）。2 つのロケールをそろえて保つ。
- `distribution/fdroid/works.merc.keryx.yml` — `fdroiddata` のレシピの下書き。手作業でマージ
  リクエストとして提出する（各項目の説明は
  [`distribution/fdroid/README.md`](../distribution/fdroid/README.md) を参照）。
- `release.yml` がすべてのリリースに添付する `fdroid-version.json`（上記「リリース（CD）」参照）。
  レシピの更新チェックはこれを最新の安定版リリースから読むので、F-Droid は新しいリリースを自動で
  検出する —— 通常の `Tags` チェックでは、`versionCodeOf` がビルド時に versionCode を計算するため
  検出できない。リリースごとの手作業は無い: リリースノートは GitHub Release の本文で、レシピの
  `Changelog` フィールドからリンクされる。マージリクエストの CI が更新チェックを
  実行するので、最初の提出はこのファイルが付いた安定版リリースを待つ必要がある。

F-Droid のサーバー上のビルドがローカルと違わなければならない点:

- **Debian の JDK 25。** Gradle ビルドは JDK 25 の toolchain を対象とし、`settings.gradle.kts` は通常
  これを `foojay` リゾルバーにダウンロードさせるが、F-Droid の scanner はそのプラグインを拒否する。
  レシピは Debian の `openjdk-25-jdk-headless` をインストールし、ビルド前に `sed` で `foojay` の行を
  削除するので、Gradle はインストール済みの JDK を見つける。
- **OAuth クライアント識別子をプロパティで渡す。** F-Droid は API キーを自分では取得しないため、
  レシピに公開の Dropbox App Key と OneDrive Client ID（`-PdropboxAppKey`、`-PoneDriveClientId` ——
  どちらもシークレットの無い PKCE パブリッククライアント）を持たせる。Google Drive には不要:
  `fdroid` flavor に Google Drive は無い。
- **Linux での `:androidApp:assembleFdroidRelease` に Kotlin/Native のダウンロードも Apple 向けタスクも
  無い**ので、Maven Central・Google Maven・JitPack・Gradle プラグインポータル以外からは何も取得しない。

F-Droid のビルドがリリースの APK を再現できるために保たなければならない点:

- **入力が同じであること。** レシピの Dropbox App Key / OneDrive Client ID は、`release.yml` がビルドに
  使う値（`DROPBOX_APP_KEY` / `ONEDRIVE_CLIENT_ID` シークレット）と完全に同じでなければならない ——
  `BuildConfig` に埋め込まれるので、違う値だと APK が変わる。公開の PKCE クライアント識別子なので、
  そのままレシピに書いてよい。本番のアプリ登録を作り直して識別子が変わったときは、GitHub のシークレット、
  レシピの下書き、`fdroiddata` のレシピを一緒に更新すること。
- **APK に環境依存のものを入れないこと。** `androidApp/build.gradle.kts` は、環境で変わりうる AGP の
  出力 2 つを無効にしている: `dependenciesInfo.includeInApk`（署名ブロック内の Google 向け依存関係
  レポート。F-Droid の scanner も拒否する）と `vcsInfo`（`META-INF/version-control-info.textproto` の
  git の状態）。これらを無効にした状態で、macOS でビルドした `fdroid` APK と、F-Droid の buildserver
  イメージでレシピの編集（`rm androidGms`、`sed` の行）を当ててビルドしたものは、JDK の配布物
  （Debian の OpenJDK と Temurin）やチェックアウトのパスが違っても、署名を除いてバイト単位で一致した。
  R8 を有効にした後もこれは変わらない: R8 の出力（とマッピング）は入力が同じなら決定的で、macOS で
  ビルドした R8 縮小済みの `fdroid` APK は buildserver イメージでのビルドとバイト単位で一致し、
  `fdroid scanner` も問題を検出しなかった。Gradle プラグインや、ビルド時のデータを APK に書き込むものを
  足したとき、また AGP / R8 の更新や `proguard-rules.pro` の変更をしたときは、確認し直すこと。

`fdroid scanner` の検出が、ソースでもビルドした APK でも**ゼロ**であることが、依存グラフの変更が
守るべき条件である。`androidApp`、`:androidGms`、Android の依存関係を触った後は、F-Droid 自身の
`buildserver` イメージ（`registry.gitlab.com/fdroid/fdroidserver:buildserver`）で実行すること。
`ci.yml` の「Verify the fdroid flavor has no Google Play services (Linux)」ステップは最もありそうな
リグレッションをブランチへの push のたびに検出するが、Play 開発者サービスと無関係な新たなプロプライエタリ依存までは
検出しない。

## 署名・公証（Compose 版 macOS）

> この節は、もうリリースしていない Compose 版 macOS ビルドの話。macOS のリリースは SwiftUI アプリで、
> `package-macos` が Developer ID 署名と公証を行う。「リリース（CD）」の「SwiftUI macOS アプリ」を参照。

Compose 版のパッケージ成果物は **ad-hoc 署名**（実質未署名）。ローカルでの動作・開発には支障ないが、以下が
必要になったら **Developer ID Application** で署名する（Apple Developer Program の有償登録が前提）:

- 他 Mac への配布（Gatekeeper を通す）。
- macOS で Keychain アクセス時の許可ダイアログを消す（安定した署名アイデンティティにより ACL が固定される）。

> [!CAUTION]
> **0.x のまま署名を導入する場合は注意が必要。** jpackage が `.app` を署名するため、その**後**に
> `Info.plist` を編集するとバンドルの署名シールが壊れる。カスタム URI スキームは
> `macOS { infoPlist { extraKeysRawXml } }` 経由なのでこれには該当しない
> （jpackage が署名する plist に最初から含まれている）。残るのは `restoreMacOsShortVersion` だけで、
> これはメジャーバージョンが `0` のときしか走らない。その書き戻しには既に `resealMacOsBundle` による
> 再署名が続く（前述のバージョン処理の節を参照）が、これは **ad-hoc** 再署名であり、このビルドが
> 署名 identity を一切設定していないため `-` をハードコードしている。したがって **0.x のまま**
> Developer ID 署名を導入する場合は、`resealMacOsBundle` にその identity を渡すよう変更する必要がある
> （Developer ID 署名の上に ad-hoc で再署名すると、それを黙って置き換えて公証も通らなくなる）。
> 1.0.0 以降は書き戻しも再署名も走らず、jpackage 自身の署名がそのまま残る。

手順の概要:

1. Apple Developer Program に登録し、**Developer ID Application** 証明書を login keychain に導入する
   （`security find-identity -v -p codesigning` に表示されること）。
2. `composeApp/build.gradle.kts` の `macOS {}` に署名を追加する。

   ```kotlin
   macOS {
       signing {
           sign.set(true)
           identity.set("Developer ID Application: <Name> (<TEAMID>)")
       }
   }
   ```

   秘密情報を VCS に載せない場合は `~/.gradle/gradle.properties` の
   `compose.desktop.mac.signing.identity` に置く。
3. 配布用に公証する場合のみ、app-specific password を用意して `macOS { notarization { appleID/password/teamId } }`
   を設定し、`./gradlew :composeApp:notarizeDmg` を実行する。ローカル確認だけなら公証は不要。

Keychain 利用のための特別な entitlement は不要（`get-task-allow` を付けないことだけ担保する。jpackage の
Developer ID 署名は hardened runtime を付与するため要件を満たす）。トークン保存の仕組みは
[sync-architecture.ja.md](sync-architecture.ja.md) の「クラウド認証（OAuth PKCE + オフラインアクセス）> トークン保存先」を
参照（Dropbox だけでなくすべてのプロバイダーを扱う）。

## 設定メモ

- 構成キャッシュ（configuration cache）は `gradle.properties` で無効化している
  （`generateBuildConfig` タスクが config-cache 安全でないため）。安全性を確認せずに再有効化しないこと。
- `-Xexpect-actual-classes` を付与して expect/actual クラスの Beta 警告を抑制している。
- `nativeDistributions.modules` に **`jdk.security.auth`** を含めている。dbus-java の SASL EXTERNAL
  認証が非 Windows 環境で `com.sun.security.auth.module.UnixSystem` を使うため。外すと jlink イメージ
  自体は作れてしまうが、パッケージした `.deb`/`.rpm` だけが `NoClassDefFoundError` で落ちる
  （`./gradlew run` はフル JDK なので気づけない）。したがって **Linux のパッケージ検証は `run` ではなく
  `createDistributable` で生成した `bin/Keryx` を起動して行うこと**。これはトレイだけでなく
  java-keyring の Secret Service 経路にも効く。
- dbus-java（MIT）は全プラットフォームに同梱されるが、実行時に触るのは Linux のみ（トレイ + 通知）。
  バージョンは java-keyring が推移的に持ち込む版に固定している。`de.swiesend:secret-service` が
  `org.freedesktop.dbus.errors.Error` を参照しており、dbus-java 5 でこのクラスが移動したため、
  上げると Linux のキーリングが壊れる。
