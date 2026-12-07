# DB スキーマ

[English](db-schema.md)

対象: ローカル SQLite（SQLDelight 管理）。`.sq` ファイルは
`shared/src/commonMain/sqldelight/works/merc/keryx/app/data/local/db/` にある。

実ファイルのパスはプラットフォームによって異なる: デスクトップは `AppDirs.appDataDir()/keryx.db` を開き、Android は
`Context.getDatabasePath("keryx.db")`（`<dataDir>/databases/`。`AppDirs.appDataDir()` の `<dataDir>/files` ではない）を開く。
`platform/DatabaseFile.kt` の `databaseFilePath()` がこれを解決し、ドライバ経由ではなくパスで動作するコード
（`DatabaseMerger`、`DeltaExporter`）は常にこれを経由しなければならない。

## 設計方針

- 全テーブルは SQLDelight（`.sq`）で管理。`articles_fts` のみ生 SQL（`FtsManager`）で別途作成する。
- **同期対象のテーブル**は `feeds`、`articles`、`tags`、`feed_tags`、`folders`、`global_settings` で、後述の端末ローカルの
  列（`articles.search_text`。フィードの取得状態は専用のテーブルにある）は除く。同期対象の行へのローカルの変更は
  すべてトリガーが `sync_outbox` に記録し、差分として送る——[sync-architecture.ja.md](sync-architecture.ja.md) 参照。
- 論理削除は `deleted_at`（NULL = 生存）。同期タイムスタンプは `updated_at`。
- **last-write-wins のタイムスタンプは前にしか進まない。** last-write-wins のタイムスタンプを書くローカルの書き込みは
  すべて行の上で `MAX(今の時刻, 前の値 + 1)` を書き、フィールドごとのスタンプは自分のフィールドが実際に変わったときだけ
  進める。マージが順序をつけられるのは時刻の違う書き込みだけで、同じ時刻だと値で決めるタイブレーク規則
  （[sync-architecture.ja.md](sync-architecture.ja.md) 参照）で決まる。この規則はどちらが後の書き込みかを知らないので、
  行の今の値と同じ時刻の書き込み（1 ミリ秒の中の 2 回の書き込みや、マージがその時刻を取り込んだ直後の書き込み）は
  古い値に負けうる。特に、削除と、それを打ち消す操作に同じ時刻がつくことはない: `tags` / `folders` の `updated_at` と
  `feeds.deleted_updated_at` は、論理削除、名前による作り直し（既存の行を復活させる `reactivateByName`）、再購読
  （`stampResubscribed`）でこのように進むので、作り直した行は削除前の行と区別できる。これで同着になるのは、2 台の端末で
  別々に行った書き込みの間だけになる。対象のスタンプ: `feeds.updated_at`（コンテンツ）、`custom_title_updated_at`、
  `folder_updated_at`、`sort_order_updated_at`、`deleted_updated_at`。`articles.read_at`、`starred_at`、`deleted_updated_at`
  （スターと削除は別々のグループで、それぞれ自分の前の値より大きく打刻する）、`body_updated_at`。
  `tags.name_updated_at` / `color_updated_at` / `sort_order_updated_at`。`folders.name_updated_at` /
  `sort_order_updated_at`。`feed_tags.updated_at`。`global_settings.updated_at`。
- **id は動くことがあり、書き込みがそれを解決する。** タグ・フォルダー・フィード・記事は id を振り直されることがあり
  （v2→v3 移行、同期マージの同一性の処理、フィード更新のリダイレクトによる統合）、移動はすべて `ks_id_remap` に記録する。
  そうした id を受け取る書き込みはすべて、**書き込み文そのものの中で** id を解決する——行がその id を持っていれば
  そのまま、なければ `ks_id_remap` が写す先の id。そのため、古い id で発行された書き込み（開いていたリネーム欄、
  キューに積まれたフィードリストの書き込み、ドラッグ）は、何にも当たらずに終わることも外部キー違反になることもなく、
  移った先の行に適用される。解決は文の一部であって文の前の読み取りではないので、トランザクションの最初の書き込みより
  前に読み取りが増えず、振り直しが割り込む隙もない。行も要る読み取りは、同じ文の中で解決する。解決するクエリは
  下の各テーブルに挙げる。
- 真偽値・タイムスタンプは **INTEGER（`Long`）**。真偽値は 0/1、時刻は Unix ミリ秒。

### スキーマのバージョン

- `PRAGMA user_version`（現在 3）。desktop では `DatabaseDriverFactory` がこれを見て create/migrate を駆動し、Android では
  `AndroidSqliteDriver` が自身の `onCreate`/`onUpgrade` で駆動する。SQLDelight は最大のマイグレーションファイル + 1 で
  バージョンを導出するので、スキーマを変える場合は `<移行元バージョン>.sqm` を追加する。
- バージョン 2（`1.sqm`）は `articles.deleted_at` / `deleted_updated_at` を追加する。
- バージョン 3（`2.sqm`）は、同期の管理情報（後述）を追加し、`feeds` の `etag` / `last_modified` / `error_count` /
  `last_error` を `feed_fetch_state` に移し（`ALTER TABLE … DROP COLUMN`、SQLite 3.35 以上）、`tags` / `folders` を、
  フィールドごとのスタンプを持ち、`UNIQUE(name)` がなく、各行の移行前 id を `v2_id` に持つ形に作り直し（外部キーは有効の
  ままで、`foreign_key_check` に新しい違反は現れない。フィードが存在しない `feed_tags` のリンクは捨てられる——子の退避と
  復帰の手順は `2.sqm` を参照）、`articles.body_updated_at` を追加し、スター付きかつ削除済みの記事のスターを、その削除の
  時点で外れたものとして記録し（「articles」参照）、`search_text` が生の `content` / `summary` と同じままの記事を
  `ks_search_pending` に登録する。新しいスタンプの初期値は `updated_at`。続いて `AfterVersion(2)` コールバック
  （`domain/TagFolderIdRekey.kt`。各プラットフォームのドライバーと `DatabaseMerger` のクラウドファイル移行に
  `KERYX_SCHEMA_CALLBACKS` として配線済み）が、すべてのタグとフォルダーの id を名前から導かれた id
  （`IdGenerator.tagId` / `folderId`）に振り直し、各移動を `ks_id_remap` に、組 `(v2_id, id)` を `ks_v2_edge` に記録する。
  べき等で、2 度走らせても何も変わらない。
- スキーマを変えるときは `domain/MergeSchema.EXPECTED_SCHEMAS`（`DatabaseMerger.validateSchema` が参照する）、
  `domain/TransportSchema`（差分ファイルのスキーマとそのマイグレーション）、記録用トリガーが比較する列の一覧を一緒に
  更新する。同期対象のテーブルや列を新しく足すときは、同じ変更でそのマージのフィールドグループとスタンプも定める:
  グループにも畳み込み規則（`RowFold`: 最も早い `created_at`、記事の最も遅い `cached_at` / `updated_at`、NULL 以外で
  最大の `v2_id`）にも属さない列は端末間で食い違う。同一性のマージが id とそれが書き換える参照を移すのは畳み込み規則
  ではないので、`feeds.url` のような `UNIQUE` の列や、フィードのフォルダーのような値として持つ参照には、なおグループが要る。
- `user_version` がビルドのスキーマより新しいファイルは決して開かない: desktop は何も書き込む前に
  `DatabaseTooNewException`（`data/local/DatabaseSchemaGuard.kt`）を投げる。Apple の `createDriver` は
  `NativeSqliteDriver` でファイルを開く前に同じガード（`requireSupportedSchemaVersion`）を走らせ、`KeryxSdk.start()` が
  それを取り出して（`findDatabaseTooNew`）Swift にエラーとして投げる。Android の open helper は既定でダウングレードを拒否する。

## テーブル一覧

`feeds` / `feed_fetch_state` / `articles` / `tags` / `feed_tags` / `folders` / `global_settings` / `sync_state` /
同期の管理用テーブル / `articles_fts`（仮想）。

### feeds

`id`(PK, UUID), `url`(UNIQUE), `site_url`, `title`, `description`, `favicon_url`,
`custom_title`, `folder_id`(FK→folders, NULL可),
`deleted_at`, `updated_at`, `created_at`, `sort_order`, `folder_updated_at`(NULL可),
`sort_order_updated_at`(NULL可), `custom_title_updated_at`(NULL可), `deleted_updated_at`(NULL可)。

- `url` は購読の一意キーだが主キーではない（URL が変わっても同一フィードとして扱うため）。
- `id` は新規購読時に（リダイレクト解決済みの）`url` から **UUIDv5** で決定的に生成する
  （`IdGenerator.feedId`）。同じフィードは全デバイスで同一 id になるため、同期マージ（feeds を `id` で
  照合）が独立購読されたフィードを収束でき、記事 id（`feed_id` から導出）も一致する。既存 url の再購読は
  既存 id を再利用する。導いた id が使えないとき（`feeds.isIdTaken`）は、新規購読はランダムな id（`IdGenerator.newId`）を
  取る: 別の URL の行が持っている（恒久的なリダイレクトで移ったフィードで、upsert するとその行の URL を書き換えてしまう）か、
  `ks_id_remap` が別の id へ写しているときで、書き込みが別のフィードへ解決してしまう id を持つ行は決して生じない。この判断は
  購読のトランザクション自身の読み取りで行う。
- **フィードの id は動くことがある。** 恒久的なリダイレクトは id を保つので、移動したフィードの URL で新たに購読された
  フィードは、その URL を別の id で持つ。1 つの URL を持った 2 つのフィード id は同一性の辺（`ks_feed_edge`）であり、同期
  マージ——または、同じホストへの恒久的なリダイレクトが別のフィードの URL に着いたフィード更新——が、その同一性の
  フィードをすべて正規の id（最小の id）へ、記事・タグの結び付き・取得状態・生のフォルダー割り当てとともに移し、移動を
  `ks_id_remap`（kind `feed`）に記録して古い行を削除する（[sync-architecture.ja.md](sync-architecture.ja.md) の
  「フィードと記事の同一性」参照）。フィード id を解決する書き込み（上の「id は動くことがあり…」）: `feeds.sq`:
  `softDelete`、`stampResubscribed`、`reviveAfterMerge`、`updateCustomTitle`、`updateFaviconUrlIfMissing`、`updateContent`、
  `updateUrl`、`recordRedirectEdge`、`updateFolder`、`updateSortOrder`、`updateFolderAndSortOrder`。`feed_fetch_state.sq`:
  `upsertValidators`、`incrementErrorCount`、`resetErrorCount`、`markGone`。`feed_tags.sq`: `upsert`。`articles.sq`:
  `insert`、`insertIfAbsent`、`markAllReadByFeed`（と一覧のクエリ `watchByFeed`）。`feeds.resolveId`
  （`FeedRepository.resolveFeedId`）は同じ解決を読み取りとして行い、公開された振り直しの対応表が読み込まれる前に復元する
  保存済みのフィードのフィルターや、移動の前に描画された行からのフィード更新に使う。`feeds.getByIdResolved`（id 指定の
  更新）と `feeds.groupForMove`（`moveFeed` の移動先のグループ）は、解決と行の読み取りを 1 つの文で行うので、間に
  コミットされたマージが、削除したばかりの行の id を返すことはない。`feeds.reviveAfterMerge` は、利用者がどちらかの
  フィードをまだ購読していたのにリダイレクトの統合で削除済みになったフィードを、打刻した再購読として復活させる。
- `updated_at` は内容グループのスタンプ。capture のトリガーはこれを見ないので、既存の行では記録される変更と一緒にしか
  動かさない: `upsert` は書く列が変わったときだけ、`updateUrl` は URL が変わるときだけ（かつ別のフィードがそれを持って
  いない間だけ）、`updateContent`（リフレッシュの内容の書き込み）はサイトの URL、タイトル、説明のどれかが変わるときだけ。
  送られずに動いたスタンプは、ほかの端末の後の内容の変更に、この端末では勝ち、向こうでは負けてしまう。
- `deleted_at` で論理削除。再購読時に NULL へ戻す。
- `folder_id` はフィードが属するフォルダー（1フィード = 最大1フォルダー）。タグ（`feed_tags`、多対多）とは
  独立した分類軸。`feeds.upsert`（購読・リフレッシュ用）はこの列に一切触れない設計にしており、
  フォルダー割り当ての変更は `feeds.updateFolder` / `updateFolderAndSortOrder` 経由でのみ行う（購読・
  リフレッシュで上書きされない）。
- **`folder_id` / `folder_updated_at` はキャッシュである。** 正はフィードの生の割り当て `ks_feed_folder_raw`（後述）——
  勝った版が書いたままのフォルダー id とスタンプで、そのフォルダーが論理削除されていても——である:
  `updateFolder` / `updateFolderAndSortOrder` がそれを書き、マージがそれに記録し、送信がそれを運ぶ。生の値は書き換えない
  （正規の id へ読み替えず、この端末がそのフォルダーの行を持たないときも置き換えない）ので、同着はどこでも同じ値で決まる
  （[sync-architecture.ja.md](sync-architecture.ja.md) の「マージ」参照）。差分同期以前のファイルの孤立した参照だけは
  NULL として記録する。ビュー `ks_feed_folder_resolved` が `folder_id` を解決し——生の id を `ks_id_remap` で 1 段読み替えた
  フォルダーが存在して生きていればそれ、そうでなければ NULL——、`folder_updated_at` は生のスタンプである。生の行、
  フォルダー（追加・削除・復活）、`ks_id_remap` のフォルダーの項目のどれかが変わると、トリガーが同じ文の中で両方を
  書き直す。そのため、削除されたフォルダーに割り当てられたフィードは「フォルダーなし」と表示され、そのフォルダーが
  復活すると、生の割り当てがまだそれを指していればそこに戻る（フォルダーの削除はそのフィードも「フォルダーなし」へ移す。
  「folders」参照）。記録用トリガーはこの導かれた 2 列を見ず、生の変更を記録する。`updateFolder` は feeds の行を先に
  書くので、存在しないフォルダーは引き続きその FOREIGN KEY が拒む。
- `folder_updated_at` / `sort_order_updated_at` / `custom_title_updated_at` / `deleted_updated_at` は
  **ユーザー編集フィールド（フォルダー割り当て・並び順・手動リネーム・購読状態）それぞれのスタンプ**で、マージでは
  それぞれ独立に後勝ちになる。内容の `updated_at` と切り離すことで、他デバイスのリフレッシュが手動の編集を打ち消さない。
  フィールドを編集するクエリだけがそのスタンプを打ち、`upsert`（リフレッシュ）は一切触らない——ただし再購読は、
  グループ末尾の新しい `sort_order` と一緒に `sort_order_updated_at` を打刻する。NULL = そのイベント無し（「時刻 0 に
  発生」とは区別）。購読解除は `softDelete`、再購読は `subscribeFeed` 内の `stampResubscribed` が `deleted_updated_at` を
  打刻する。

### feed_fetch_state（端末ローカル、非同期）

`feed_id`(PK, FK→feeds), `etag`, `last_modified`, `error_count`（既定 0）, `last_error`。

- この端末が最後にそのフィードを取得したときに得た情報。同期は決してしない: ほかの端末のバリデータ（`etag` /
  `last_modified`）を使うと、この端末が取得したことのない内容について条件付きリクエストを送ってしまい、エラーは
  それを見た端末のものだからである。行は最初の取得時に作る。行の無いフィードは「未取得、エラーなし」として扱う。
- バリデータは取得元の url に属する: **フィードの `url` が変わると破棄する**（トリガー
  `ks_fetch_state_validators_url_change`。`error_count` と `last_error` は残す）。url を変えたのが何であれ（マージ、
  フィードの同一性の統合、恒久リダイレクト）、次の取得は無条件になる。refresh は自分の url の書き込みとリダイレクトの
  統合の後にバリデータを保存し、それも行がバリデータの取得元の url をまだ持っている間だけ（`upsertValidators` が文の中で
  確かめる）である。フェッチ中にマージがフィードを移しているかもしれないからである。
- フィード一覧は `error_count > 0`（またはフィードが gone、後述）でエラー扱いとしてフラグを立てる——つまり、
  **この端末で**取得に失敗したとき。`FEED_TIMEOUT_RETRY_COUNT` は無関係な別の定数で、`FeedFetcher` が1回の
  フェッチを諦めるまでのリトライ予算（`core/Constants.kt`）。
- `last_error` は直前の取得失敗の生のエラーテキストか、410 Gone のフィードでは固定の内部マーカー
  `FEED_ERROR_REASON_GONE`（`"gone"`、`markGone` が書き込む）を持つ。410 は恒久的でリトライ対象ではないため意図的に
  `error_count` を増やさないので、このマーカーがフィード消失の唯一の目印であり、フィード一覧の目印（専用のローカライズ済み
  ツールチップ付き。カラムの値はユーザーに表示しない）の判定に使われる。次回の取得成功時に `resetErrorCount` がクリアする。

### articles

`id`(PK), `feed_id`(FK→feeds), `guid`, `url`, `title`, `summary`, `content`, `author`,
`published_at`, `thumbnail_url`, `is_read`, `read_at`, `is_starred`, `starred_at`, `cached_at`,
`search_text`, `updated_at`, `created_at`, `deleted_at`, `deleted_updated_at`, `body_updated_at`(NULL可)。
`UNIQUE(feed_id, guid)`。
インデックス: `feed_id`、`is_read`、`is_starred`、および一覧の並び順用の複合インデックス
`(published_at DESC, created_at DESC, id DESC)`。

- `id` は `(feed_id, guid)` から **UUIDv5** で決定的に生成する（`IdGenerator.articleId`）。同じ記事は
  全デバイスで同一 ID になるため、同期マージ（記事を `id` で照合する）が既読・スターを後勝ちで
  伝播できる。既存行は `insert` の `ON CONFLICT(feed_id, guid)` が既存 ID を保持する（`insertIfAbsent` は既存行に触れない）
  （決定的生成は新規行のみに効く）。
- **記事の id は動くことがある。** フィードがその同一性の正規の id へ移るとき、その各記事は
  `(正規のフィード id, guid)` をキーとし、そのキーの最小の id へ移る。1 つのキーの行が複数あれば rowid が最大の行が
  残り（ほかはそれに畳んで削除する）、rowid を保つ。移動は `ks_id_remap`（kind `article`）に記録する。解決する書き込み:
  `updateReadStatus`、`updateReadStatusByIds`（集合として）、`updateStarStatus`。`insert` / `insertIfAbsent` はフィード id を
  解決して記事 id は渡されたままにする。離れた id は、移った行が今そのキーを持つ記事のものなので、挿入は衝突の対象に
  当たる。`resolveId` / `getByIdResolved` は時間をまたいで保持された id を解決し、`movedIdsIn` / `rekeysOnto` は、id の
  集合のうちどれが移ったか、移動がどの id に着いたかを答える（`HomeViewModel`。[app-architecture.ja.md](app-architecture.ja.md)
  の「id の振り直し」参照）。
- 既読の競合解決は `read_at` で後勝ち。スターは `starred_at` で後勝ちの独立したグループで、削除（後述）とは別に決める。どちらも状態が実際に変わったときだけ打刻される（`updateReadStatus` / `updateStarStatus` が変化を条件にしている）ため、既読の記事を再度開いても `read_at` は更新されない。
- `body_updated_at` は本文自身のスタンプで、マージが 1 つの版からまとめて取る `content`・`summary`・`title`・`url`・
  `author`・`published_at`・`thumbnail_url` に対するもの。`insert` / `insertIfAbsent` は新しい行でこれを入れ、本文の列が
  実際に変わったときだけ進める。既読・スター・削除の書き込みは決して触れないので、記事を開いただけの端末が、自分の
  古い本文で別の端末の新しい本文に勝つことはない。`updated_at` は行の汎用のタイムスタンプ（どの書き込みでも進む）の
  ままで、どのマージグループのキーでもない。列が NULL 可なのは `2.sqm` が追加するからにすぎず、どの書き込みも値を入れる。
- `content` は `summary` より優先して表示。両方 NULL の場合、その場にローカライズされた「本文なし」の
  プレースホルダーを表示する（外部ブラウザーで開くリンク／ボタン付き）。自動で何かが開くことはない。
- `search_text` ＝ `content`（無ければ `summary`）の HTML タグを除去した平文を、検索用に `normalizeForSearch`
  （全角 ASCII を半角にし、1 文字ずつ大文字小文字を畳み込む。大文字にしてから小文字にするので、FTS5 の大文字小文字の
  畳み込みと同じく `ς` と `σ`、`ſ` と `s` が同じになる。点のない `ı` はそのまま）で畳み込んだもの。両方 NULL なら `""`。
  挿入・更新時に計算する（`ArticleRepository`、`HtmlText.toSearchText`。`FtsManager` の再計算も同じ関数を使う）。
  **端末ローカル**で、派生データなので同期しない。同期マージが本文を埋めた、または変えた記事は `ks_search_pending` に
  登録し、次の `FtsManager.indexMissing()` が索引を作る前に `search_text` を再計算する（新しく挿入された記事は `""` から
  始まる）。`indexMissing()` は登録されたままの行を飛ばす。
  - **畳み込まれていない行。** この版より前の版は、平文を畳み込まずに保存していた。そうした行は行そのものから見分ける。
    畳み込みの結果には ASCII の大文字も全角 ASCII の文字も残らず、畳み込むと大文字小文字の形からは元に戻らない文字に
    変わる文字——ケルビン記号（`k` に変わる）、`ſ`（`s` に変わる）、`ς`、`İ` など少数（全体は畳み込みから導く
    `FtsManager.UNNORMALIZED_SEARCH_TEXT_CHARS`）——も残らないので、`search_text` が `GLOB '*[A-Z！-～…]*'`
    （`FtsManager.UNNORMALIZED_SEARCH_TEXT_GLOB`。文字クラスにはそれらの文字も並ぶ）に一致すれば畳み込まれていない。
    それらの文字も見分けるのは、2 文字の語の `LIKE` の形も FTS5 の畳み込みも、ユーザーが入力した語からそれらに届かない
    ため。移行が済んだことを示す印は持たない。
    毎日の `rebuildIndex()` は、待ち行列の行を再計算した後、そうした行を独立した処理ですべて畳み込む。この処理は行を
    `ks_search_pending` に登録しないので、行を索引から外すことはない（畳み込めなかった行——その間に本文が変わった行、
    変換で例外が出た行——は値をそのまま保ち、索引に残り、次の再構築でもう一度試される）。
    そのためアップグレード後の最初の再構築はそうした行をすべて 1 回ずつ畳み込み（畳み込んでも値の変わらない行には触れない）、それが済むと
    検索は本文を十分に絞り込めるようになる。この再構築は前回から 24 時間が経つと実行の時期を迎えるが、実行するのは
    起動時か定期的なバックグラウンド処理の中だけで、しかも更新や同期が動いていない間だけなので、それより遅れることが
    ある——デスクトップでアプリが動いていない間、Apple で次に起動するまで（起動時にしか実行しない）、Android が
    バックグラウンド処理を遅らせている間、更新の最中など。それまでそうした行は本文に関係なく検索の候補に残るので、結果はそれまでも
    正しい。畳み込まれていない文字が、大文字小文字の形で届くそれ以外の大文字（キリル文字や `É` など）だけの行は
    見分けられない。その行は本文が変わるまで
    以前の値のままで、検索は語をどの大文字小文字で入力してもそれを見つける（後述の「articles_fts」参照）。
  - **古い版に戻した場合。** 以前の（リリース済みの）版は、どの語も入力されたまま、幅を畳み込まずに問い合わせる。
    その `LIKE` と trigram 索引は ASCII の大文字小文字を区別しない（trigram 索引はそれ以外の文字の大文字小文字も
    区別しない）。そのため古い版に戻すと、全角で入力した語は長さに関係なく、畳み込む前に全角で綴っていた本文を
    見つけられなくなる。また ASCII 以外の大文字を含めて入力した 2 文字の語（`Éa`）も、その `LIKE` がその大文字小文字を
    畳み込まないので、畳み込む前にそう綴っていた本文を見つけられなくなる。その間に以前の版が書いた行は畳み込まれて
    いない。再びアップグレードすると、それらの行は次の日次の再構築で畳み込まれるまで、本文に関係なく検索の候補に残る。
- **削除されていないか、スター付きの記事は表示される**: `(deleted_at IS NULL OR is_starred = 1)` で、読むときに決める。
  一覧・未読数・検索・`aliveFlagsIn` / `idsByFeeds` の照会・すべて既読にする、のすべてがちょうどこの判定を使う
  （`articles.sq`。生の SQL と Kotlin には `data/local/ArticleVisibility.kt`）ので、スターがキャッシュ削除に負けることはない。
- `deleted_at`（NULL = 削除されていない）で論理削除し、`deleted_updated_at` をその専用の後勝ちスタンプとする。コンテンツ
  更新・既読の変更がマージで削除を上書きしないよう `updated_at` とは分離する。削除を**ローカルで発生させる**のは
  キャッシュ削除（`softDeleteExpired`）のみで、スター付き記事は削除しない。マージは他の端末の削除を、クラウドから
  記事を復活させるのではなく伝播する。スター（`is_starred` を `starred_at` で）と削除は**独立した 2 つのマージグループ**で、
  グループをまたぐ規則は持たないので、行がスター付きかつ削除済みになることがある（ある端末のスターと別の端末の
  キャッシュ削除をどちらの順序でマージしても、また同一性の統合が 2 行を 1 つに畳んでも）。`2.sqm` は、バージョン 2 が書いた
  そうした行——バージョン 2 は隠していた——のスターを、削除の時点で外れたものとして記録する（ローカル DB でも、マージが
  移行する pre-delta のクラウドファイルでも同じ）ので、アップグレード後も表示されない。スターはスターのグループにしか
  触れない（`updateStarStatus`）。この端末で既に削除済みの行のスターを外すと削除の取り消し（`deleted_at` を NULL にし、
  `deleted_updated_at` を進める）も打刻するので、その記事は次のキャッシュ削除まで表示されたままになる。削除されていない行の
  スターを外しても削除には触れないので、他の端末がそれより前に行った削除があとから届けば、その記事は表示されなくなる。
- ここでは行を物理削除しない。例外は、フィードの同一性の統合が 1 つの記事の余った行を残る行に畳んで削除する場合だけ
  （上述）。`getByFeedAndGuid` / `getGuidsByFeed` は削除済みの行も意図的に含め（フィード更新が削除済みの記事を追加し直さない
  ため）、`insert` / `insertIfAbsent`（フィード更新）は `deleted_at` に触れないので、更新が削除済み記事を復活させることはない。

### tags / feed_tags

`tags`: `id`(PK), `name`, `color`, `sort_order`, `deleted_at`, `updated_at`, `created_at`,
`name_updated_at`, `color_updated_at`, `sort_order_updated_at`, `v2_id`（NULL 可）。

- `id` は作成時の名前から **UUIDv5** として決定的に生成される（`IdGenerator.tagId`。大小区別あり、完全一致）。
  同じ名前のタグは全デバイスで同じ id を持つので、id で照合する同期マージは、各端末で独立に作成された同名タグを
  1 行に収束させる。リネームしても id は変わらない——つまり id は「元の名前」から導かれたものであり、その元の名前で
  後から作成すると派生 id が使用中になるため、ランダム UUIDv4 にフォールバックする（`tags.insertIfNameAbsent` が
  1 文の中で両者を選ぶ）。
- **タグの id は動くことがある**（v2→v3 の振り直し、マージの同一性の処理。上の「id は動くことがあり…」参照）。解決する
  書き込み: `tags.sq` の `updateName`・`updateColor`・`softDelete`、`feed_tags.upsert`、`articles.markAllReadByTag`。
  `insertIfNameAbsent` は `ks_id_remap` が写す id を使用中として扱うので、新しい行がそうした id を取ることはなく、解決が
  新しく作った行へ逸れることもない。
- `v2_id` は v2→v3 の振り直しの前に行が持っていた id（移行後に作られた行では NULL）。列そのものは何も決めない:
  `(v2_id, id)` は同一性の辺（`ks_v2_edge`）であり、マージはこの辺を通して、2 台がアップグレード前に別々の名前へリネーム
  した行を 1 つの正規の id——その同一性の最小の行 id で、移行前の id は候補にならない——へ移す（`domain/V2IdentitySql.kt`。
  [sync-architecture.ja.md](sync-architecture.ja.md) の「タグとフォルダーの同一性」）。transport ファイルがこれを運び、マージや
  畳み込みは非 NULL で最大の値を残すので、どの端末も同じ値に行き着く。一時的な列: [known-issues.ja.md](known-issues.ja.md) の
  「`tags.v2_id` / `folders.v2_id` は一時的で、いずれ削除する必要がある」を参照。
- `name` は **UNIQUE ではない**（スキーマバージョン 3 で制約を廃止）: リネームが同名の作成と交差すれば同名の行が併存し
  （作成ダイアログは生きている行どうしの重複を引き続き警告する。`NameValidation`）、UI は序数で区別する。名前による検索は
  非一意インデックス `tags_name` が支える。名前でタグを解決するすべての経路（作成・再有効化）は、その名前の 1 つの
  **正規の行**（生きている行を優先し、次に最も早い `created_at`、最後に最小の id。`tags.getByName`）に着地する。
- 名前・色・並び順は、それぞれ自分のスタンプで後勝ちにする（`feeds` の利用者が編集するフィールドと同じ）ので、
  2 台が同じタグの別々のフィールドを変えれば、両方の変更が残る。`updated_at` は作成・削除・再有効化を打刻する。
`feed_tags`: `feed_id` + `tag_id`（複合 PK）, `deleted_at`, `updated_at`。タグの付け外しは `deleted_at` で表現。

### folders

`id`(PK), `name`, `sort_order`, `deleted_at`, `updated_at`, `created_at`, `name_updated_at`,
`sort_order_updated_at`, `v2_id`（NULL 可）。

- `id` は作成時の名前から **UUIDv5** として決定的に生成される（`IdGenerator.folderId`）。仕組みは `tags.id`
  と同じ（名前空間は別なので、同名のタグとフォルダーが同じ id を持つことはない）で、派生 id が使用中（または
  `ks_id_remap` が写す id）のときのランダム id へのフォールバックも同様。フォルダー id を解決する書き込み: `folders.sq` の
  `updateName`・`softDelete`・`updateSortOrder`、`feeds.sq` の `updateFolder`・`updateFolderAndSortOrder`・`getByFolder`・
  `nextSortOrderInGroup`、`articles.markAllReadByFolder`。
- `v2_id`: `tags.v2_id` と同じ（上記参照）。
- `name` は **UNIQUE ではない**（スキーマバージョン 3 で制約を廃止）。理由は `tags.name` と同じ: リネームが同名の
  作成と交差すれば同名の行が併存し、序数で表示される。非一意インデックス `folders_name` が名前による検索を支え、
  名前による検索はその名前の正規の行に着地する（上の `tags` と `folders.getByName` を参照）。
- 名前と並び順は、それぞれ自分のスタンプで後勝ちにする。`updated_at` は `tags` と同じく作成・削除・再有効化を打刻する。
- タグとは独立した分類軸。1フィード = 最大1フォルダー（`feeds.folder_id`、多対多ではない）ため、
  `feed_tags` のような中間テーブルは持たない。
- フォルダー削除時は `FolderRepository.deleteFolder` が同一トランザクションで、紐づくフィードを「フォルダーなし」へ
  移し（各フィードの生のフォルダー割り当ての、タイムスタンプ付きの通常の変更として。`feeds.updateFolderAndSortOrder`）、
  そのあとフォルダー自体を論理削除する。この移動は他の移動と同じように同期されるので、他デバイスでもそれらのフィードは
  割り当て解除される。削除と並行して別デバイスがそのフォルダーへ移したフィードは生の割り当てを保ち、フォルダーが
  復活すれば戻る（上の `feeds` を参照）。UI 側（`groupFeedsByFolder`）は、同期が届くまでの間のために、削除済み/存在しない
  フォルダーを指すフィードを今も「フォルダーなし」として防御的に扱う。

### global_settings（KVS, 同期対象）

`key`(PK), `value`（プレーンな文字列 — int/boolean は `toString()` でエンコードし、JSON ではない）,
`updated_at`。既知キー:

| キー | 型 | デフォルト |
| --- | --- | --- |
| `read_timeout_seconds` | INTEGER | 30 |
| `cache_retention_days` | INTEGER \| "null" | 30（"null" = 無期限） |
| `article_list_default_unread_only` | boolean | false |

### sync_state（KVS, 非同期）

`key`(PK), `value`。既知キー: `last_synced_at`（Unix ミリ秒）, `ks_device_id`（現在の世代でのこの端末の同期 ID）,
`ks_generation`, `ks_last_seq`（この端末が最後に確定した差分）, `ks_attempt`（送信中のファイル: 番号・名前・outbox の
上限・全量送信かどうか）, `ks_pointer_rev`, `ks_received_at`（この端末が最後に受信を終えた時刻）, `ks_bases`（JSON:
この端末が自分の世代のベースについて知っていること）, `ks_legacy_stub_rev`, `sync_index_pending`（同期のマージのコミットから、
検索インデックスがそれに追いつくまで存在し、索引付けの失敗を次の同期で再試行させる）。端末ローカルで、クラウドとの接続を
解除・切り替えると（`last_synced_at` と `sync_index_pending` 以外）消す。

### 同期の管理情報（端末ローカル、非同期）

| テーブル | 内容 |
| --- | --- |
| `sync_outbox` | `seq`(PK, AUTOINCREMENT), `tbl`, `pk`, `pk2`（`feed_tags` のみ: タグ id）, `heavy` — 同期対象の行へのローカルの変更 1 件につき 1 行。トリガーが追記する。送信用に記録された同一性の辺（後述の辺の表を参照）も 1 件につき 1 行: `tbl` は `folder_v2_edges` / `tag_v2_edges`（`pk` は移行前の id、`pk2` は行 id）か `feed_edges`（`pk` は `a`、`pk2` は `b`）。受信のマージは、クラウド側と等しくなった同期対象の行のエントリを削除し、クラウドが同じ本文を持つ記事の `heavy` のエントリを light にする（`OutboxPruneSql`。[sync-architecture.ja.md](sync-architecture.ja.md) の「受信」参照） |
| `sync_capture` | 1 行だけ: `enabled`（接続中は記録する）, `full_pending`（全量送信が必要） |
| `sync_merging` | マージのトランザクションの中にだけ存在する印の行。記録を止める |
| `sync_applied` | `name`(PK) — マージ済みのクラウドファイル |
| `sync_cursor` | `device`(PK), `seq` — 端末ごとに、すべてをマージし終えている差分の最大番号 |
| `ks_search_pending` | `rowid`(PK) — `search_text` の再計算が必要な記事 |
| `ks_search_awaiting_body` | `id`(PK) — マージが本文なし（軽量行）で挿入した記事。本文が届くか、日次 rebuild が索引するまで検索索引に入れない |
| `ks_feed_folder_raw` | `feed_id`(PK), `folder_updated_at`, `folder_id` — フィードごとの生のフォルダー割り当てで、`feeds.folder_id` / `folder_updated_at` の正（「feeds」参照）であり、マージが生と生で比べる値、送信が運ぶ値でもある。フィードごとに 1 行で、フィードと一緒に（トリガーで）作られ、既存のフィードの分は `2.sqm` が埋める。`folder_id` は書かれたまま保つので、この端末が行を持たないフォルダーの同一性の別名を指すことがあり（`ks_id_remap` で解決する）、NULL になるのはフォルダーなしか、差分同期以前のファイルの孤立した参照だけである。参加でも接続解除でも残す |
| `ks_id_remap` | `kind` + `old_id`（複合 PK）, `new_id` — 振り直しすべての記録: 行が持っていた id と、移った先の id。`kind` `tag` / `folder`: v2→v3 の振り直し（`domain/TagFolderIdRekey.kt`）と、同期マージによる同一性の正規の id への移動。`feed` / `article`: 同期マージやリダイレクトによる統合が、フィードと、統合されたフィードの各記事を正規の id へ移したもの。マージは同一性の別名すべてについて記録し、他の端末のファイルだけ、または同一性の辺だけが指す別名も含む（フィードの生のフォルダー割り当てがそれを指すことがある）。記録は必ず `domain/IdRemapSql.kt` を通し、移動を足すたびに種類の中で連鎖を畳む（`a → b` の後に `b → c` なら `a → c`・`b → c` が残る。元へ戻す移動では、再び生きた id の項目を消す）ので、引くのは 1 回で済み、旧 id を持つ行は存在しない（`insertIfNameAbsent` と `feeds.isIdTaken` は写される id を使用中として扱う）。書き込みはこの表を通して解決し（上の「id は動くことがあり…」）、同期マージはこの表の移動も同一性の辺として読むので、この端末が離れた id も、移った先の同一性に残る。データベースの外で保持される id もこれに従う——タグ・フォルダー・フィードの移動は `local_settings.json` と `HomeViewModel` に公開され（`domain/IdRemaps.kt`）、記事 id は 1 つずつ解決する（`articles.resolveId`）: [app-architecture.ja.md](app-architecture.ja.md) の「id の振り直し」参照。無期限に保持するので、再適用しても何も変わらない。新規作成 DB では、何かが振り直すまで空 |
| `ks_v2_edge` | `kind` + `v2_id` + `id`（複合 PK）— タグとフォルダーの同一性の辺（`kind` は `tag` / `folder`）: 移行前の id と、それを持つ行が振り直された先の行 id の組。v2→v3 の振り直しが `v2_id` を持つすべての行について書き、マージのたびに（クラウドファイルの辺の表と、クラウドと main の行のうち `v2_id` を持つものの `(v2_id, id)` を）加える。転送ファイルは `folder_v2_edges` / `tag_v2_edges` として運び、capture 有効でマージ用マーカーが無いときに加わった辺は `sync_outbox` にも記録される（トリガー `ks_capture_v2_edge_insert`）。正規の id はその同一性の最小の行 id（[sync-architecture.ja.md](sync-architecture.ja.md) の「タグとフォルダーの同一性」参照） |
| `ks_feed_edge` | `a` + `b`（複合 PK、`WITHOUT ROWID`）— フィードの同一性の辺: ある時点で同じ `url` を持った 2 つのフィード id の組で、書く側が `a < b` に正規化したもの。マージのたびに（main とファイルの間、ファイルの中で気付いた URL の衝突と、転送ファイルの `feed_edges` を）書き、同じホストへの恒久的なリダイレクトが別のフィードの URL に着いたフィード更新も書く（`feeds.recordRedirectEdge`）。転送ファイルは `feed_edges` として運び、capture 有効の間に加わった辺はすべて `sync_outbox` に記録される（トリガー `ks_capture_feed_edge_insert`）——ほかの capture のトリガーと違い、マージの中でも記録する。端末が衝突に気付くかどうかは到着順に左右されるため。正規の id は連結成分のうち（バイト順で）最小の id（[sync-architecture.ja.md](sync-architecture.ja.md) の「フィードと記事の同一性」参照） |

2 つの辺の表はどちらも増えるだけの集合——辺でつながる id は 1 つの同一性——で、削除はせず、参加時にも接続解除時にも
消さない（辺は 2 つの id についての事実であり、接続についてのものではない）。全量送信とベースは表全体を運び、通常の
差分は outbox に記録された辺を運ぶ（運ぶ生のフォルダー割り当てが別名を指すときは、その別名の連結成分のフォルダーの辺も）。
それ以外のこれらの表も、`sync_state`、`feed_fetch_state`、`articles_fts` も、端末の外に出ることは決してない: 転送ファイルは
同期対象のテーブルだけから作り、フィードの `folder_id` / `folder_updated_at` はその `ks_feed_folder_raw` の行から取る
（[sync-architecture.ja.md](sync-architecture.ja.md) の「転送用スキーマ」と「送信」参照）。

### articles_fts（FTS5 仮想テーブル、SQLDelight 管理外）

```sql
CREATE VIRTUAL TABLE articles_fts USING fts5(
  title, search_text,
  content='articles', content_rowid='rowid',
  tokenize='trigram'
);
INSERT INTO articles_fts(articles_fts) VALUES('rebuild');
```

外部コンテンツ方式でインデックスのみ保持し、本文は `articles.search_text` を参照する。

- **ライブ DB の `articles_fts` は決して DROP しない。** 索引が端末の外に出ることはない: 転送ファイルは同期対象の
  テーブルだけから作る — [sync-architecture.ja.md](sync-architecture.ja.md) の「FTS5 の扱い」参照。
- フィード更新・同期マージの後は `FtsManager.indexMissing()` で**未索引の新記事だけを増分投入**する。
  全 `'rebuild'` はホットパスでは決して使わない — `O(索引済みテキスト全体)` で重すぎるため。
- 全再構築（`rebuildIndex()` ＝ `'rebuild'`）は日次アイドル pass（`local_settings.lastFtsRebuiltAt` の
  24h ゲート ＋ `ActivityCenter` のアイドル）でのみ行い、増分投入以降に本文が更新されて古くなった既存行を
  作り直す。
- `'rebuild'` はアトミックかつ `busy_timeout` 待ちなので、実行中の検索が 0 件に後退することはない——ただし再構築が
  `busy_timeout` 以内に書き込みロックを手放す場合に限る。それより長く待った検索は `SQLITE_BUSY` で失敗し、
  `ArticleRepository.search` は結果なしを返す（[sync-architecture.ja.md](sync-architecture.ja.md) の「FTS5 の扱い」を参照）。

**起動時に `FtsManager.ensureIndexed()` が、テーブルが無ければ作成し、未登録の記事を補完する。**
Android はこれより軽い `ensureIndexedIfTableAbsent()` をプロセス起動のたびに呼び（`WorkManager` のウェイクアップ含め
1日最大約96回）。テーブルが既にあれば、毎回 `indexMissing()` の `O(記事数)` スキャンを再実行せず、即座に no-op で返る。Apple の SDK は `KeryxSdk.start` でテーブルを作る（`createTable()`、
best effort）ので、シーンが active になる前に行った購読にも索引を入れる先のテーブルがあり、active になってから
`prepareSearchIndex()` が補完する。

`tokenize='trigram'` は SQLite ≥3.34 を必要とするが、AOSP 自身の SQLite ビルドはこれを提供しない
（どの API レベルでも FTS5 自体を含んでいない）— Android の `DatabaseDriverFactory` actual はバンドル
SQLite を使う。理由と撤退条件は `.claude/rules/android-sqlite-bundling.md` を参照。

**trigram トークナイザは 3 文字未満の語からトークンを生成しない** — その `MATCH` は無音で 0 件を返す。検索の最小文字数
（`core/Constants.kt` の `SEARCH_MIN_TERM_LENGTH`、2）は trigram の下限（`TRIGRAM_MIN_TERM_LENGTH`、3）より小さいため、
2 文字の語は `articles_fts` を使わず、`articles` の title と `search_text` へのバインドパラメータ化・エスケープ済みの
`LIKE '%語%'` で照合する（`data/local/FtsSearch.kt`）。

**検索構文は 2 段階で評価する。`articles_fts` 自体は変えない。** `core/SearchQuery.kt` の `parseSearchQuery` が
クエリを `SearchQuery` に変換する — AND でつなぐ `Term` の `OrGroup` と、除外する `Term`。各 `Term` は文字列、
フレーズかどうか、`title:` だけが対象かどうか、単語単位かどうかを持つ（構文は
[external-spec.ja.md](external-spec.ja.md) §7 を参照）。`FtsSearch` はそのうえで次のようにする。

1. **SQL で一致の上位集合を取る。** 各語は、取りうる幅のすべての形（`searchVariants`: 全角 ASCII を半角にした形と、
   ASCII を含む語ではその全角形を入力どおり・小文字・大文字で）の OR として、部分一致で問い合わせる。3 文字以上の語は
   `a.rowid IN (SELECT rowid FROM articles_fts WHERE articles_fts MATCH ?)` で、各形を引用符付きの FTS5 文字列に
   する（`title:` の語は `title :` 列フィルターの後ろに置く）ので、ユーザーの入力が FTS5 の構文として読まれることは
   ない。2 文字の語はエスケープ済みの `LIKE`。まとまり同士は AND、まとまりの中の語は OR でつなぐ。単語単位の語（`AI`）は
   単語の境界に絞る — 列がその語そのもの、その語で始まる、終わる、またはその語を含むかで、いずれも前後が ASCII の英数字で
   ない文字であること（`GLOB`。語自体は GLOB のメタ文字を含まない）。3 文字以上の語は、これを `MATCH` に足す。これで
   `AI` が `said` や `MAIL` をすべて拾うことはなくなる。各候補の最終判定は Kotlin が行う。**タイトルと本文は問い合わせ方が
   違う。** タイトルはフィードが書いたままで保存し、`search_text` は畳み込んで保存しているため。
   - **タイトル**: 2 文字の `LIKE` は幅のすべての形で問い合わせる。単語境界の `GLOB` は `lower(title)` に対して評価し、
     全角 ASCII の英字・数字（Ａ–Ｚ、ａ–ｚ、０–９）か、畳み込みでは ASCII になるが `lower()` では変わらない少数の文字
     （`İ`、ケルビン記号、`ſ`）を含むタイトルは、幅と大小文字を判定できるのは Kotlin だけなので候補に残す。全角の
     記号だけでは残さない。記号は ASCII の記号に畳み込まれ、パターンはそれをすでに境界として扱うため。
   - **本文（`search_text`）**: `LIKE` と `GLOB` は畳み込んだ語だけで問い合わせる（2 文字の `LIKE` は、幅を畳み込んだうえで
     各文字の大文字小文字——入力どおり・小文字・大文字——のすべての組み合わせでも問い合わせる。畳み込まれていない行の
     判定から漏れた行は、そのどれかの形で綴っているため）。
     どちらも `search_text GLOB '*[A-Z！-～…]*'`（前述の畳み込まれていない行の判定。大文字小文字の形で届かない文字も
     並ぶ）と OR でつなぎ、畳み込まれていない行を候補に残す。
   - `MATCH` はどちらでも幅のすべての形で問い合わせ、畳み込んだ語でも問い合わせる。トークナイザーは本文を保存する
     ときの畳み込みと一部の文字（`İ`）を違うように畳み込むため。除外の語は、単語単位で
   ないときだけ、しかも実際の列への `NOT (… LIKE …)` でだけ SQL 上で除外する — 索引は日次の再構築まで行の古い本文を
   持ちうるので索引では除外しない — ので、Kotlin なら残す記事を SQL が落とすことはない。
2. **候補ごとに Kotlin で正確に判定する。** `SearchQuery.matches` は、候補の `title` と `search_text` を
   `normalizeForSearch`（全角 ASCII U+FF01–U+FF5E を半角にし、1 文字ずつ上記のとおり大文字小文字を畳み込む。長さは
   変わらない）にかけたもの
   に対して、単語境界（単語単位の語の前後が ASCII の英数字でないこと）とタイトル限定の語を守って評価する。フレーズが
   タイトルと本文をまたいで一致することはない。ハイライト（`markTerms`）も肯定の語を同じ方法でマークする。

肯定の 3 文字以上の語 1 つだけのまとまり（AND の語）があれば、それらの語の `MATCH` と JOIN し（最大
`SEARCH_MAX_RANK_TERMS` 個、64）、FTS ランク順に並べる。なければ `published_at DESC, created_at DESC, id DESC`
順 — つまり `OR` のまとまりに入っていない 3 文字以上の語が 1 つでもあれば関連度順。
肯定の語がすべて 2 文字のクエリは絞り込む索引がないため、`SEARCH_FALLBACK_RESULT_LIMIT`（200）件の一致で
打ち切る — スコープの `WHERE` が返し Kotlin の判定を通った行を数え、カーソルはそこまでしか読まない。`title:` 以外の語が必要
なときだけ本文を読んで畳み込み、`title:` の語だけのクエリは `search_text` を選択しない。SQL がバインドする値は最大
`SEARCH_MAX_BOUND_PARAMETERS`（500）個で、バインドパラメータ数のもっとも低い上限（999）と SQLite の式の深さの
上限から十分に離している。それを超えるまとまりや除外は SQL から外し（候補は上位集合のまま）、Kotlin だけで判定する。

既知の制約（[external-spec.ja.md](external-spec.ja.md) §7 に記載）。次の 2 つはタイトルだけのもの（本文は畳み込んで
保存しているので、畳み込んだ語で見つかる）: 1 つの語の中で全角と半角が混ざった表記（「ＡI」）は見つからない。2 文字の語は
`LIKE` の ASCII だけの大文字小文字の畳み込みのままなので、それ以外の文字（全角文字を含む）の大文字小文字は問い合わせる形の
どれかと一致する必要がある — SQL がその候補を返さないため、Kotlin が一致と判定する機会がない。半角カナはどこでも畳み込まない。
以前の版が畳み込まずに保存した本文は、毎日の再構築で畳み込まれるまで、全角と半角が混ざった 3 文字以上の語を見逃すことがある。
`MATCH` は幅をそろえた形でしか問い合わせないため。`İ` を含めて綴った 3 文字以上の語も、トークナイザーが `İ` を畳み込まない
ため、同じく見逃すことがある。

**検索は選択中の `ArticleFilter` でスコープされる。** `FtsSearch.search(rawQuery, scope)` は `articleScopeSql` の `WHERE`
フラグメントを付加し、そのフィルタに対応する `articles.sq` の一覧クエリが表示するのと行単位で同じ集合にする（非対称性も
含めて——[app-architecture.ja.md](app-architecture.ja.md) の「`ArticleFilter` から独立した検索」参照。`HomeViewModel` が
どのスコープを渡すかもそこにある）。スコープは `EXISTS (...)` の述語で、いくつのフィードにまたがってもバインドパラメータは
最大 1 個で済み、`SEARCH_FALLBACK_RESULT_LIMIT` はスコープの内側に適用されるので、無関係なフィードのヒットが上限を埋める
ことはない。

## local_settings.json（keryx.db 外・非同期）

保存先: アプリデータディレクトリ直下（`AppDirs.appDataDir()`。macOS: `~/Library/Application Support/Keryx`）。
セットアップ完了判定 = ファイル存在。

| キー | 型 | デフォルト |
| --- | --- | --- |
| `themeMode` | string | "system" |
| `fontSizeScale` | number | 1.0 |
| `refreshIntervalMinutes` | int | 30 |
| `startMinimized` | boolean | false |
| `cloudStorageType` | string\|null（`"dropbox"` / `"google_drive"` / `"onedrive"` / null=ローカルのみ。`CloudStorageType.id`） | null |
| `notificationEnabled` | boolean | true |
| `lastCacheCleanupAt` | int\|null | null |
| `lastFtsRebuiltAt` | int\|null | null（FTS 全再構築の 24h ゲート。日次 heal で更新） |
| `updateCheckIntervalHours` | int | 24 |
| `lastUpdateCheckAt` | int\|null | null |
| `windowWidth` / `windowHeight` / `windowX` / `windowY` | number\|null | null（ウィンドウの floating 状態の位置・サイズ。`windowPlacement` とは独立に保持し、最大化/フルスクリーン解除時の復帰先になる） |
| `windowPlacement` | string | "floating"（"floating" \| "maximized" \| "fullscreen"。未知の値は floating として復元） |
| `feedListPaneWidth` / `articleListPaneWidth` | number | 260 / 360 |
| `collapsedFolderIds` | string[] | `[]`（フォルダの既定は*展開*なので、畳まれている方だけを記録する） |
| `expandedTagIds` | string[] | `[]`（タグは逆に既定が*折り畳み*で、サイドバーを短く保つ） |
| `lastFilter` | string\|null | null |
| `lastArticleId` | string\|null | null |
| `lastFocusedPane` | string\|null | null |
| `lastUnreadOnly` | boolean\|null | null（記事一覧の「すべて」/「未読」モード。「スター付き」モードはセッション中のみで保存しない） |
| `lastUnreadOnlyStarred` | boolean\|null | null（スター付きフィルタ専用。`lastUnreadOnly` とは独立） |
| `lastNewestFirst` | boolean\|null | null |
| `appMenuBarVisible` | boolean\|null | null（Linux KDE Global Menu: null=自動（`RegisterWindow` が成功するまで表示し、その後非表示）。true/false は Ctrl+M またはエクスポートされた「メニューバーを表示」チェックボックスによる明示的な上書き。`com.canonical.AppMenu.Registrar` が存在しない環境では効果なし） |
| `meteredSyncMode` | string\|null | "deltas_only"（従量制回線で自動クラウド同期がどこまで行うか: `"never"`、`"deltas_only"`（差分のみ。大きな転送の手前で止まる）、`"always"`。Android と iOS でのみ設定でき、OS のデータセーバー / 低データモードより優先されることはない——[sync-architecture.ja.md](sync-architecture.ja.md) の「ネットワークゲート」参照。後のビルドで値が増えても古いビルドでファイル全体の decode が失敗しないよう、enum ではなく文字列で保存する。新規インストールは `"deltas_only"` で始まる。キーがないファイルは読み込み時（`LocalSettingsStore.load`）に `syncOnMeteredNetwork` から移行する: true なら `"always"`、それ以外は `"never"` で、未知の値も同じ扱い。トレードオフ: `"deltas_only"` は `syncOnMeteredNetwork` を false にして保存するので、これを選んだ状態で旧版に戻して再アップグレードすると `"never"` に戻る（安全側）） |
| `syncOnMeteredNetwork` | boolean | false（`meteredSyncMode` の旧来のオン・オフ形式。`meteredSyncMode` に既知の値がないときだけ読む。古いビルドに戻しても安全側で動くよう、`meteredSyncMode == "always"` として今も書き込む） |
| `faviconMissedAt` | object（フィード ID → Unix ms） | `{}`（更新時の favicon 探索がそのフィードで最後に何も見つけられなかった時刻。そのフィードは `FAVICON_RETRY_INTERVAL_MS`（24 時間）の間は探し直さない。それより古いエントリは、追加のたびに削除する。端末ローカルで同期対象外） |

## キャッシュ削除

`cache_retention_days` に基づき、起動時に前回削除から 24 時間以上経過していればバックグラウンドで実行。
スター付き記事とフィードごとの最新 10 件は保持期間に関わらず削除しない（別の端末のキャッシュ削除が削除したスター付き記事も、そのまま表示される。上の `articles` 参照）。`null`（無期限）なら実行しない。
削除は行の物理削除ではなく**論理削除**（`articles.deleted_at` / `deleted_updated_at` を刻む）で、削除が
クラウドから復活せず同期マージで伝播する。古いトゥームストーンの物理回収は将来対応。

キャッシュ削除は `cached_at`（その記事がフィード内に最後に見えた時刻）で判断する。同期が `cached_at` の変化を
運ぶのは日付が変わったときだけなので、自分ではそのフィードを更新しない端末には、ほかの端末の `cached_at` が最大で
約 1 日遅れて届くことがあり、保持期間の境目にあるスターなしの記事を、毎回の同期が正確な値を運んでいた頃より最大
1 日早く削除することがある。スター付きと最新 10 件の保護は変わらない。

## favicon・サムネイル

画像バイナリは DB に持たず URL のみ保持（同期対象外）。favicon は Coil3 の `AsyncImage` で表示するが、記事サムネイル（`thumbnail_url`）の表示は α では省略している。
