# Keryx

[English](README.md)

**One reader. Every device.**

ローカルファースト・クロスプラットフォームな RSS リーダー

🌐 **ウェブサイト**: <https://keryx.merc.works/ja/>

## 特徴

- **マルチデバイス同期**: クラウドストレージ経由（Dropbox / OneDrive / Google Drive — Android の
  Google Drive は Google Play 開発者サービスが必要なため、それが無い端末では Dropbox と OneDrive に対応）、
  または自分の Nextcloud サーバー経由（[Nextcloud で同期する](#nextcloud-で同期する)を参照）
- **軽量な同期**: 通常は変更した分だけを送るので、同期がすぐ終わり、通信量もわずかです
- **ローカルファースト**: 中央サーバーなし、同期機能を使わなければローカルで完全に動作
- **高速なローカル全文検索**: 記事本文・タイトルを対象に、キーワードで瞬時に検索
- **タグ・フォルダーによるフィード整理**: タグは横断的に複数付与、フォルダーは階層的に分類
- **RSS 2.0 / Atom 1.0 対応**: RSS 1.0/RDF も緩く解釈
- **OPML インポート・エクスポート**: 他の RSS リーダーとの相互移行・バックアップに対応
- **日本語・英語 UI**: システムの言語設定に合わせて表示
- **完全無料**: フリーミアムなし、試用期間なし、広告なし
- **オープンソース**: ソースコードが公開されており、誰でも検証・改変可能

## ダウンロード

<a href="https://play.google.com/store/apps/details?id=works.merc.keryx"><img src="https://play.google.com/intl/ja/badges/static/images/badges/ja_badge_web_generic.png" alt="Google Play で手に入れよう" height="80"></a>
<a href="https://f-droid.org/packages/works.merc.keryx/"><img src="https://f-droid.org/badge/get-it-on-ja.svg" alt="F-Droid で入手" height="80"></a>
<a href="https://snapcraft.io/keryx"><img src="https://snapcraft.io/static/images/badges/jp/snap-store-black.svg" alt="Snap Store から入手" height="56"></a>
<a href="https://apps.apple.com/jp/app/keryx-rss-reader/id6821582850"><img src="https://toolbox.marketingtools.apple.com/api/v2/badges/download-on-the-app-store/black/ja-jp" alt="App Store からダウンロード" height="56"></a>

| プラットフォーム | 動作要件 | 入手先 |
| --- | --- | --- |
| Windows | x86_64 | [リリースページ][releases] の `.msi`／ポータブル版 ZIP |
| macOS（ネイティブアプリ） | Apple Silicon 搭載の Mac、macOS 14（Sonoma）以降 | [リリースページ][releases] の `.dmg` |
| Linux | x86_64 / arm64 | [Snap Store](https://snapcraft.io/keryx)、または [リリースページ][releases] の `.deb`／`.rpm`／ポータブル版 ZIP |
| Android | Android 8.0 以降 | [Google Play](https://play.google.com/store/apps/details?id=works.merc.keryx)、[F-Droid](https://f-droid.org/packages/works.merc.keryx/)、または [リリースページ][releases] の `.apk` |
| iOS / iPadOS | iOS / iPadOS 17 以降 | [App Store](https://apps.apple.com/jp/app/keryx-rss-reader/id6821582850) |

[releases]: https://github.com/shimataro/keryx/releases

F-Droid 版は Google Drive 同期に対応していません（Dropbox・OneDrive・Nextcloud は通常どおり使えます）。

> [!IMPORTANT]
> **Windows**: コード署名証明書を用意するまでの間、`.msi` は未署名のため、初回実行時に
> Windows SmartScreen が「WindowsによってPCが保護されました」という警告を表示します。
> 「詳細情報」→「実行」の順にクリックして続行してください。
>
> **Android**: Google Play または F-Droid からインストールする場合、追加の手順は不要です。リリースページの `.apk` は
> 直接配布するサイドロード版のため、初回インストール時に「提供元不明のアプリ」の許可を求められます。

Keryx は起動した後、フィード一覧の下にある通知センター・タスクトレイ・設定の「アップデート」から（macOS では、メニューバーの
**Keryx →「アップデートを確認…」**から、または設定の「一般」に従って自動的に）、新しいリリースの
確認・ダウンロード・インストールを自分自身で行えます。そのため、上記の Windows と Android の手順が
必要なのは最初のインストールのときだけです。Keryx 自身がダウンロードしたファイルはブラウザ経由の
ダウンロードではないため、Windows SmartScreen の「未署名ファイル」プロンプトは出ません。Android の
「提供元不明のアプリを許可する」設定も最初の一度だけで、アップデートのたびに許可し直す必要はありません。

アプリ内アップデートに対応するのは、macOS 版、Windows の `.msi`／ポータブル版、Linux の
ポータブル版、そして Android の `.apk`（リリースページ配布分）です。Linux の `.deb`／`.rpm` や Snap で
インストールした場合は、代わりにリリースページを開きます——新しいバージョンがあることは Keryx が
教えてくれますが、その場でのインストールまでは行いません。`.deb`／`.rpm` はパッケージマネージャで
更新してください。Snap は Snap Store によって自動で更新されるので、リリースページから何かを
ダウンロードする必要はありません。Google Play からインストールした場合は Google Play がアップデートを行うため、
アプリ内アップデート機能は表示されません。F-Droid 版はアップデートを F-Droid クライアントに任せており、
アプリ内のアップデート機能そのものを持ちません。iOS/iPadOS 版も App Store がアップデートを行うため、
アプリ内アップデート機能はありません。

## Nextcloud で同期する

初回のセットアップか、設定の「クラウド同期」で **Nextcloud** を選び、サーバーのアドレス（例: `cloud.example.com`）を
入力して、サーバーのページでサインインします。いくつか知っておいてほしいことがあります。

- サーバーには、端末が信頼する証明書の **HTTPS** で接続できる必要があります。`http://` のアドレスは受け付けません。
- Keryx は同期データをファイルの中の **`Keryx` フォルダー**に保存します。Keryx が受け取るアプリパスワードはアカウント全体に
  アクセスできますが、Keryx が使うのはこのフォルダーだけです。アプリパスワードはサーバーの「設定 → セキュリティ → デバイスと
  セッション」からいつでも取り消せ、Nextcloud 36 以降ではそこでファイルへのアクセスだけに制限することもできます。Keryx で
  連携を解除すると、サーバーにも取り消しを依頼しますが、これはベストエフォートです。サーバーに接続できなかったり、依頼が
  受け付けられなかったりした場合はサーバー上に残るので、「デバイスとセッション」を確認し、残っていればそこで取り消してください。
- 同期のアップロードはサーバー上の通常のファイル変更なので、サーバーが同期ファイルの**以前の版**を保存したり、アップロードごとに
  **アクティビティ**に記録したりすることがあります。
- Nextcloud のデスクトップクライアントでファイルをコンピューターに同期している場合は、その選択同期の設定で `Keryx` フォルダーを
  除外するとよいでしょう。

何がどこに送られるかの詳細は [PRIVACY.ja.md](PRIVACY.ja.md#nextcloud) を参照してください。

## 開発用ドキュメント

- [設計ドキュメント一覧](docs/README.ja.md)
- [ビルド方法・開発環境のセットアップ](docs/setup.ja.md)
- [パッケージング（配布用アプリの作成）](docs/build.ja.md)

## その他

- [プライバシーポリシー](PRIVACY.ja.md)
- [利用規約](TERMS.ja.md)
- [ライセンス（MIT）](LICENSE)

Apple、Apple ロゴ、App Store は Apple Inc. の商標です。
Google Play および Google Play ロゴは Google LLC の商標です。
