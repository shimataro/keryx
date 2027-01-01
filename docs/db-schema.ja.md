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
- 論理削除は `deleted_at`（NULL = 生存）。行の last-write-wins のスタンプは下に挙げる。
- **last-write-wins のタイムスタンプは前にしか進まない。** last-write-wins のタイムスタンプを書くローカルの書き込みは
  すべて行の上で `MAX(今の時刻, 前の値 + 1)` を書き、フィールドごとのスタンプは自分のフィールドが実際に変わったときだけ
  進める。ただし、フィードに対する利用者自身の編集（名前、フォルダー、購読、動かしたフィードの位置）のものは、今と同じ値への編集でも、
  編集するたびに進む: 今と同じ名前を付け直すと、ほかの端末のそれより前の改名に勝つ。`feeds.updated_at` はフィードの内容が変わったときだけ進む
  （下の `feeds` 参照）。マージが順序をつけられるのは時刻の違う書き込みだけで、同じ時刻だと値で決めるタイブレーク規則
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
- **トランザクションは、どのプラットフォームでも始めた時点で書き込みロックを取る。** desktop
  （`ImmediateTransactionSqliteDriver`）と Android（`ImmediateTransactionAndroidDriver` が呼ぶ
  `beginTransactionNonExclusive`）は `BEGIN IMMEDIATE` で始め、Apple は SQLiter 自身の `BEGIN` の直後に何も変えない書き込みを
  実行する（`ImmediateTransactionDatabaseManager`）。同期マージのトランザクションも同じ（`DatabaseMerger.beginMergeTransaction`）。
  開始に失敗したトランザクションが、そのスレッドに登録されたまま残ることはない。deferred なトランザクションが書く前に読むと、書く時点で
  ロックを昇格させる必要があり、別の接続が書き込み中だと SQLite はその昇格を `busy_timeout` を待たずに即座に
  `SQLITE_BUSY` で失敗させる。最初にロックを取っておけば、競合はすべて `busy_timeout` までの待ちになる。
- 真偽値・タイムスタンプは **INTEGER（`Long`）**。真偽値は 0/1、時刻は Unix ミリ秒。

### スキーマのバージョン

- `PRAGMA user_version`（現在 5）。desktop では `DatabaseDriverFactory` がこれを見て create/migrate を駆動し、Android では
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
- バージョン 4（`3.sqm`）は、記事の本文に名前を付け（`articles.body_kind`・`body_hash`・`held_body_hash`。「articles」参照）、
  `articles` の記録用トリガーが文章の代わりに名前を見るようにし、`ks_body_location`・`ks_search_title_only` と、索引
  `idx_articles_body_unhashed`・`idx_articles_body_wanted`・`idx_sync_outbox_key` を追加する。SQL ではハッシュを
  計算できないので、既存の行の列は `data/local/ArticleBodyHashes` が次の同期の前に小分けで埋め、何も送信待ちに記録しない。
  まだ埋めていない行は、文章を持っていても `held_body_hash` が NULL である。
- バージョン 5（`4.sqm`）は `articles.deleted_cached_at`（「articles」参照。既存の削除では NULL）を追加し、`articles` の
  記録用トリガーがこの列も見るようにする。
- スキーマを変えるときは `domain/MergeSchema.EXPECTED_SCHEMAS`（`DatabaseMerger.validateSchema` が参照する）、
  `domain/TransportSchema`（差分ファイルのスキーマとそのマイグレーション）、記録用トリガーが比較する列の一覧を一緒に
  更新する。同期対象のテーブルや列を新しく足すときは、同じ変更でそのマージのフィールドグループとスタンプも定める:
  グループにも畳み込み規則（`RowFold`: 最も早い `created_at`、記事の最も遅い `cached_at` / `updated_at` / `deleted_cached_at`、NULL 以外で
  最大の `v2_id`）にも属さない列は端末間で食い違う。同一性のマージが id とそれが書き換える参照を移すのは畳み込み規則
  ではないので、`feeds.url` のような `UNIQUE` の列や、フィードのフォルダーのような値として持つ参照には、なおグループが要る。
- `user_version` がビルドのスキーマより新しいファイルは決して開かない: desktop は何も書き込む前に
  `DatabaseTooNewException`（`data/local/DatabaseSchemaGuard.kt`）を投げる。Apple の `createDriver` は
  `NativeSqliteDriver` でファイルを開く前に同じガード（`requireSupportedSchemaVersion`）を走らせ、`KeryxSdk.start()` が
  それを取り出して（`findDatabaseTooNew`）Swift にエラーとして投げる。Android の open helper は
  `onDowngrade` から同じ例外を投げ、起動画面がそれを表示する。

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
- `updated_at` は内容グループ（URL、サイトの URL、タイトル、説明、favicon の URL）だけのスタンプ。名前の変更・移動・
  並べ替え・購読解除・再購読は、それぞれ自分のスタンプだけを動かす。このスタンプまで動かすと、この端末がたまたま
  持っている URL やタイトルが、ほかの端末がその間に保存した新しいものに勝ってしまう。capture のトリガーはこれを
  見ないので、既存の行では記録される変更と一緒にしか動かさない: `upsert` はこれらの列のどれかが変わったときだけ、`updateUrl` は URL が変わるときだけ（かつ別のフィードがそれを持って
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
  発生」とは区別）。購読解除は `softDelete`、購読（新しいフィードも、購読解除済みのフィードも）は `subscribeFeed` 内の
  `stampResubscribed` が `deleted_updated_at` を打刻するので、別の端末で先に行われた購読解除に勝つ。購読中のフィードを
  もう一度追加しても打刻しない。この規則より前のバージョンで行った購読には打刻がなく、どの購読解除にも負ける。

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
`search_text`, `updated_at`, `created_at`, `deleted_at`, `deleted_updated_at`, `body_updated_at`(NULL可),
`body_kind`, `body_hash`, `held_body_hash`, `deleted_cached_at`(NULL可)。
`UNIQUE(feed_id, guid)`。
インデックス: `feed_id`、`is_read`、`is_starred`、および一覧の並び順用の複合インデックス
`(published_at DESC, created_at DESC, id DESC)`。部分インデックス `idx_articles_body_unhashed` は、文章のハッシュがまだない行を見つける。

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
- **本文には名前がある。** `body_kind`（0 なし、1 `summary` だけ、2 `content`）と `body_hash`（種別と文章の SHA-256 の 32 桁。
  `core/ArticleBody`。本文が無ければ NULL）は、記事が**持つべき**本文の名前で、同期する。`held_body_hash` は端末ローカルで、
  `content` / `summary` が実際に持つ本文の名前である。`body_hash IS NOT NULL AND held_body_hash IS NOT body_hash` の間
  （部分索引 `idx_articles_body_wanted`）、記事は本文を待っており、文章を取得するまで古い文章を（無ければ本文なしで）表示する
  （[sync-architecture.ja.md](sync-architecture.ja.md) の「本文」）。文章を書く処理は、必ず `held_body_hash` も書く。
  `body_kind` / `body_hash` が変わるのは、行が別の本文を名指すようになるときだけで、すでに名指している本文の文章を入れる場合
  （本文ファイルやフィード更新で取得したときや、同一性の畳み込みで同じ記事の別の行から取るとき）は変えない。
- `body_updated_at` は本文自身のスタンプで、マージが 1 つの版からまとめて取る本文・`title`・`url`・
  `author`・`published_at`・`thumbnail_url` に対するもの。`insert` / `insertIfAbsent` は新しい行でこれを入れ、本文の列が
  実際に変わったときだけ進める（取得した文章は、行の名前 `body_hash` が指す本文と比べる）。既読・スター・削除の書き込みは決して触れないので、記事を開いただけの端末が、自分の
  古い本文で別の端末の新しい本文に勝つことはない。`updated_at` は行の汎用のタイムスタンプ（どの書き込みでも進む）の
  ままで、どのマージグループのキーでもない。列が NULL 可なのは `2.sqm` が追加するからにすぎず、どの書き込みも値を入れる。
- フィード更新が、保存済みの本文の順位を下げることはない。`insert` は、取得した記事に `content` が無ければ保存済みの
  `content` を残し（全文配信から要約配信に変わったフィード）、本文がまったく無ければ保存済みの `summary` を残す。
  タイトル・URL などの列は取得した値にする。ただし、名指す文章がまだ届いておらず、取得した記事にも採用する本文が
  無い間は、これらの列もそのままにする。スタンプが進むと、クラウドからもう消えたかもしれない文章を名指す行が、より
  新しい本文に勝ってしまうためである。`search_text` は残した本文のものを保つ。これはマージ自身の優先順位と同じで
  ある: `content` を要約に置き換えた端末は、他のどの端末のマージも受け付けない本文を持つことになる。空白だけの
  `content` は NULL として保存し、Atom の `<summary>` を `content` の代わりにすることもない。
- `content` は `summary` より優先して表示。本文があるのにまだこの端末に無い記事は、開いたときに文章を取得する。本文の無い記事の場合、その場にローカライズされた「本文なし」の
  プレースホルダーを表示する（外部ブラウザーで開くリンク／ボタン付き）。自動で何かが開くことはない。
- `search_text` ＝ `content`（無ければ `summary`）の HTML タグを除去した平文。両方 NULL なら `""`。
  挿入・更新時に計算する（`ArticleRepository`、`HtmlText.toPlainText`）。**端末ローカル**で、派生データなので
  同期しない。同期マージが本文を埋めた、または変えた記事は `ks_search_pending` に登録し、次の
  `FtsManager.indexMissing()` が索引を作る前に `search_text` を再計算する（新しく挿入された記事は `""` から始まる）。
  `indexMissing()` は登録されたままの行を飛ばす。
- **削除されていないか、スター付きか、削除の判断に使った日より後の日にフィードで見えた記事は表示される**:
  `(deleted_at IS NULL OR is_starred = 1 OR COALESCE(cached_at / 86400000 > deleted_cached_at / 86400000, 0))`
  で、読むときに決める。`COALESCE` があるので判定は NULL にならず、否定するとちょうど隠れている記事になる。
  一覧・未読数・検索・`aliveFlagsIn` / `idsByFeeds` の照会・すべて既読にする、のすべてがちょうどこの判定を使う
  （`articles.sq`。生の SQL と Kotlin には `data/local/ArticleVisibility.kt`）ので、スターがキャッシュ削除に負けることはない。
- `deleted_cached_at` ＝ 最後のキャッシュ削除が記事の判断に使った `cached_at`。ローカルでもマージでも増えるだけで、
  バージョン 5 以降のキャッシュ削除が削除していない間は NULL である: NULL の間は、より後の `cached_at` で削除が取り消される
  ことはない。キャッシュ削除が値を記録した後は、値を持たない以前のバージョンの削除のほうが打刻が新しくても、その値で決まる。`insert` は `cached_at` を前にしか進めず、この端末で隠れている記事ではまったく動かさない
  （[sync-architecture.ja.md](sync-architecture.ja.md#同期対象の記事範囲) の「同期対象の記事範囲」）。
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
  2 台が同じタグの別々のフィールドを変えれば、両方の変更が残る。`updated_at` は作成・削除・再有効化だけを打刻する。
  改名・色変更・並べ替えでは動かないので、削除をまだ知らない端末での編集が削除を取り消すことはない（この規則より前の
  バージョンは編集のたびに動かしていた）。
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
上限・全量送信かどうか・名指す本文ファイルを一覧で見た時刻）, `ks_pointer_record`（`<format>|<generation>|<revision>`: `ks_generation` の転送形式、
その世代——ほかの世代を指す記録は以前のビルドの参加が残したもので、無視する。ただし形式 4 以降の世代を指す記録はその世代を
`ks_trailing_receive` に入れてから消す（[sync-architecture.ja.md](sync-architecture.ja.md) の「転送形式 3 からの移行」）——、
それを指すポインタのリビジョン（分からない間は空））, `ks_pointer_rev`（以前のビルドがポインタのリビジョンを置き、読んだものとみなすキー。形式 3 のポインタのとき
だけ `ks_pointer_record` に合わせて書き、それ以外では消すので、形式 4 へ移った後で以前のビルドがまた動いてもポインタを
ダウンロードし、その形式で止まる。対応する記録なしで見つかれば以前のビルドが書いたもの。
[sync-architecture.ja.md](sync-architecture.ja.md) の「同期フロー」のステップ 1 参照）, `ks_pointer_pending`（`<予約>|<1 または 0>|<replaced>|<format>`: 作成専用のポインタの
書き込みが行われた予約と、そのポインタに `"created":true` が付いていたかどうかと、`"replaced"` に何が付いていたか
（フィールドが無ければ `-`、`null`、または世代 ID）と、その形式（以前のビルドが作った記録には無い——形式 3）。書き込みの結果が分かるまで残し、応答が
失われた作成も見つけられるように、見つからなければ同じポインタをその予約で送り直して確定させられるようにする。[sync-architecture.ja.md](sync-architecture.ja.md) の
「同期フロー」のステップ 1 参照）, `ks_received_server_at`（この端末が最後に受信を終えたときの一覧のサーバー時刻。`<世代>|<端末 ID>|<ミリ秒>` の形。以前のビルドの、端末の時計による `ks_received_at` に代わる）, `ks_left_out`（JSON: フィードかタグが無いため送信から除いた行）, `ks_reset_since`（実行中のリセットを最初に試みた時刻）, `ks_catch_up_queued`（以前のビルドが送り残した分のために、`ks_feed_edge` の辺を一度送信待ちに加えた世代と端末 ID。`<世代>|<端末 ID>` の形。[sync-architecture.ja.md](sync-architecture.ja.md) の「送信」参照）, `ks_bases`（JSON:
この端末が自分の世代のベースについて知っていること）, `ks_unreferenced`（JSON: 一覧に見え、消えたと分かっていないベースと、どのベースも挙げない区分・本文ファイルと、それぞれ初めてそう見えたサーバー時刻）,
`ks_rewritten_rows`（この端末が最後に区分を書き直した後の、区分の行数の合計）, `ks_lost_body_files`（なくなった、または壊れた本文ファイルのうち、この端末が中の本文を
ほかのファイルへ入れたもの）, `ks_lost_bodies_searched`（JSON: そのために中を調べた差分とベース、調べられなかったもの。この 4 つは [sync-architecture.ja.md](sync-architecture.ja.md) の「ベースとガベージコレクション」参照）,
`ks_body_places_read`（本文のありかを読み直した、一覧上のベースと区分の名前。カンマ区切り）, `ks_unusable_body_files`（JSON: 同期が当面ダウンロードし直さない本文ファイル。
この 2 つは同じ文書の「本文」参照）,
`ks_body_places_in`（まだどのポインタも名指すと分かっていない新しい世代へ移るために離れた世代。カンマ区切り。同じ文書の「ベースとガベージコレクション」参照）,
`ks_own_listed`（JSON: `sync_applied` にあるこの端末自身の
差分の名前ごとに、一覧で見えた最新のサーバー最終更新時刻。時刻なしで見えたことがあれば `null`。[sync-architecture.ja.md](sync-architecture.ja.md) の
「受信」の手順 6 参照）, `ks_failed_downloads`（JSON: 離れようとしている、または離れた世代の、ダウンロードに失敗したファイル。
[sync-architecture.ja.md](sync-architecture.ja.md) の「二度と指さない」参照）, `ks_changes_lost_since`（この端末がマージした変更が、自分の世代の一覧にあるどのファイルにも無い状態が、いつから
続いているか。サーバー時刻）, `ks_unlisted_deltas`（マージ済みで、区分のそろった既知のベースがどれも持たないか、どれが畳み込んだか分からないのに、一覧に見えなくなった差分。カンマ区切り。
この 2 つは同じ文書の「自己修復」参照）, `ks_merged_evidence`（JSON: この端末がマージしたものがまだクラウドにあると示すベースと、それが名前で挙げたマージ済みの差分）,
`ks_changes_unproven_since`（JSON: その証拠が無く、消えていると分かったファイルや、区分が無いと分かったベースと、それぞれいつからそうなのか、そのどちらなのか。サーバー時刻）,
`ks_rejoin_preparing`（JSON: 参加し直した後に受信するファイルをダウンロードしていること、いつからもう一度試すか、それまでファイルを残すかどうか。この 3 つは同じ文書の「変更がどのファイルにも無いかもしれないとき」参照）, `ks_replacing`（この端末が、欠けたもののために置き換えようとした世代。
ポインタが別の世代を指すか、その世代をもう一度受信するまで残る。同じ文書の「自己修復」参照）, `ks_own_written`（この端末が現在の世代でアップロードしたすべてのファイルの、ハッシュを含む正確な
名前。1 行に 1 つ。手順 2 の複製の検出は、これらの名前の一覧上のファイルを決して数えない。参加で消す——[sync-architecture.ja.md](sync-architecture.ja.md) の
「同期フロー」の手順 2 と「受信」の手順 6 参照）, `ks_retire_pending`（`<old>|<new>`: リセット、自己修復、移行が置き換えた世代で、
そのポインタの書き込みが勝ったと分かったら引退させるもの——ポインタが見つからずに作ったリセットのものは、次の同期がポインタが `<new>` を指すと読んだときに限る。読めないポインタを置き換えるリセットは、自分の世代を `<old>` として記録する。自己修復は `<old>` から受信してから離れるが、
`ks_retire_lost` ではなくここに記録する。転送形式 3 からの移行と自己修復は、マーカーではなく受信の後に置く受信マーカーで引退させるので 3 つ目のフィールド `received` を付ける）, `ks_retire_confirmed`（カンマ区切りの `<old>|<new>` の組:
ポインタの書き込みに勝ったと分かっていて、まだ引退マーカーを置けていないもの）, `ks_retire_after_receive`（カンマ区切りの
`<old>|<new>` の組: ポインタの書き込みに勝ったと分かっている転送形式 3 からの移行、または
自己修復で、`<old>` を引退マーカーではなくこの端末の受信マーカーで引退させるもの。受信マーカーは、この端末の `ks_trailing_receive` が `<old>` の一覧に見えるファイルを
すべて受信済みとし、更新待ちのものも、ほかの未受信のコピーの記録も無いと示したとき、送信の後に置く。それを置けたら外し、
`<old>` への参加か、そこからの受信が終わると受信マーカー無しで捨てる——
[sync-architecture.ja.md](sync-architecture.ja.md) の「転送形式 3 からの移行」「自己修復」参照）, `ks_retire_lost`（カンマ区切り: この端末が作り、
ポインタに指されたと分かっていない世代（ポインタの書き込みに負けたもの、またはポインタに指される前に離れたもの。
`retireOwnGenerationIfNeverPointedAt`。応答が失われたポインタの書き込みが、別の端末のリセットに置き換えられる前に指していたことはありうる。[sync-architecture.ja.md](sync-architecture.ja.md) の「古い世代と退避ファイル」参照）と、ポインタが無いため、または
`"created":true` 付きか、`"replaced"` が別の世代を指すか世代を示さないポインタが別の世代を指したために、またはリセットが別の世代を指すポインタを置き換えたか、ポインタに指されたと分かっていないのに
ポインタを見つけられなかったために、受信したうえで離れた自分の世代（ポインタに指されたことがある
かもしれず、この端末が作ったとは限らない。[sync-architecture.ja.md](sync-architecture.ja.md) の「古い世代と退避ファイル」の
「二度と指さない」参照）で、引退マーカーが置け、この端末がその世代を離れ、かつ同期が読んだポインタがその世代を指さなくなるまで
残すもの）, `ks_retire_lost_after_send`（カンマ区切り: `ks_retire_lost` の世代のうち、この端末が受信したうえで離れたもので、
引退マーカーではなく、送信の後に置くこの端末の受信マーカーで引退させるもの。受信マーカーを置けたら両方のキーから外れる。
[sync-architecture.ja.md](sync-architecture.ja.md) の「二度と指さない」参照）, `ks_stale_delete_after`（同期が最後に削除を試した、
クラウドの古いファイルの名前。消せたかどうかにかかわらず記録し、次の同期の削除はその後ろから続ける）, `ks_trailing_receive`（JSON: この端末が受信したうえで離れた世代ごとに、
そこでマージ済み、カバー済み、消えていた、または使えないと分かった（それ単独で使えないと示された）ファイルの名前と、
更新待ちの新しい転送スキーマのファイルの名前を、それぞれ出会ったときの転送スキーマのバージョンと、この端末が知ったそのすべてのコピーのリビジョン（Google Drive では 1 つの名前に複数のコピーがありうる）とともに持ち、このビルドより
新しいものがまだある間は毎回の同期がアプリの更新を求める。また、一覧に見えたがまだ見ていないほかのファイルごとに、
知ったそのすべてのコピーのリビジョンを持つ。その世代のファイルを消してよくなり、一覧に見えるファイルを
すべて見て、更新待ちのファイルと、前に一覧に見えてまだ見ていないファイルがすべて消える（一覧に無く、記録したリビジョンがすべて見つからず、名前でも見つからない——前に一覧に見えたものはそこで見たと記録する。リビジョンなしで記録した更新待ちのものは消えたとはみなさない）まで、またはこの端末がその世代に参加するまで（そのとき、その世代のまだ見ていないファイルについて持つリビジョンと、更新待ちの各ファイルのバージョンは `ks_departure_copies` へ移る）残す。[sync-architecture.ja.md](sync-architecture.ja.md) の
「二度と指さない」の「離れた後の受信。」参照）, `ks_departure_copies`（JSON
`{"generation": …, "copies": {<ファイル名>: [<rev>, …]}, "pendingVersions": {<ファイル名>: <バージョン>}}`（`copies` と `pendingVersions` はそれぞれ空なら
省く。`copies` は、記録したファイルがすべてリビジョンなしで更新待ちのときに空になる）: この端末自身の世代（いる世代、または離れようとしている世代）と、そのファイル名ごとに、
通常の受信と離れる前の受信が、そのまだマージしていない各ファイルについて知ったコピーのリビジョン、すなわち、そのような一覧上の各ファイルの、一覧のすべてのエントリのリビジョン（どのダウンロードよりも前に記録する。通常の受信のベースのものは、それをダウンロードする直前に）と、それらの受信が
Google Drive でダウンロードの名前による代替でたどり着いた、または失敗したダウンロードの名前による問い合わせが見つけたコピーのリビジョン（見つけるたびに記録し、代替のものは中身を要求する前に記録する）。そのため、失敗した、
または止まった試みもそれを失わず、次の試みはファイルを消えたとみなす前にそれも問い合わせる。ほかの世代への参加で消し（クローンを
検出した後の同じ世代への再参加では残す）、その世代を離れる参加は、そのとき片付かなかったすべてのファイルのものを `ks_trailing_receive` へ移す。`ks_trailing_receive` が記録している世代への参加は、その記録がその世代のまだ見ていないファイルについて持つリビジョンと、`pendingVersions` に更新待ちの各ファイルの転送スキーマのバージョン（リビジョンなしで記録したものも含む）を加えるので、その世代を離れる受信はそれも問い合わせ、その世代を離れる参加は、その受信が片付けたもの、`sync_applied` にあるものを除き、それらのファイルを再び更新待ちとして記録する。この端末がそれの示す世代にいる間——ずっといる世代でも、離れた世代に戻っている間でも——は、その通常の受信も、その世代の `sync_applied` にないすべてのファイルのコピーを同じように記録する——そのような各差分と、この値がすでに持つ各ファイル（既知のコピーも更新待ちのファイルも）の一覧のすべてのエントリをどのダウンロードよりも前に、ベースのものは受信がそれをダウンロードする直前に、そのダウンロードと畳み込みのダウンロードが名前でたどり着いたコピーと、失敗したダウンロードの名前による問い合わせが見つけたコピーを——ので、その世代を離れる受信もそれを問い合わせる。通常のダウンロードが失敗し、その後自身の一覧と名前による問い合わせがともに見落とすファイルについてもそうである。ファイルは `sync_applied` に入るか、この端末がマージしたベースが含むようになると、受信が古い名前を `sync_applied` から外すトランザクションでこの値から外れる（何も変わらない同期は何も書かない）。ほかの世代を示すものは無視する。[sync-architecture.ja.md](sync-architecture.ja.md) の
「二度と指さない」の「離れた後の受信。」参照）, `ks_legacy_stub_rev`, `sync_index_pending`（同期のマージや、取得した本文の保存のコミットが値を 1 増やして付け、そこから、
検索インデックスがそれに追いつくまで存在し、索引付けの失敗を次の同期で再試行させる）, `shared_subscribed:<項目>|<URL>`（Apple:
共有拡張の受信箱の項目 `<項目>` で確定したフィードを購読済みであること。購読と同じトランザクションで書くので、その項目の再試行は
それを飛ばす。項目が受信箱から無くなったら消す。[app-architecture.ja.md](app-architecture.ja.md) の「Keryx へ送られたリンク」参照。
値は書いた時刻）。端末ローカルで、クラウドとの接続を解除・切り替えると（`last_synced_at`、`sync_index_pending`、
`shared_subscribed:` のキー以外）消す。

### 同期の管理情報（端末ローカル、非同期）

| テーブル | 内容 |
| --- | --- |
| `sync_outbox` | `seq`(PK, AUTOINCREMENT), `tbl`, `pk`, `pk2`（`feed_tags` のみ: タグ id）, `heavy` — 同期対象の行へのローカルの変更 1 件につき 1 行。トリガーが追記する。送信用に記録された同一性の辺（後述の辺の表を参照）も 1 件につき 1 行: `tbl` は `folder_v2_edges` / `tag_v2_edges`（`pk` は移行前の id、`pk2` は行 id）か `feed_edges`（`pk` は `a`、`pk2` は `b`）。受信のマージは、クラウド側と等しくなった同期対象の行のエントリを削除し、クラウドが同じ本文を持つ記事の `heavy` のエントリを light にする（`OutboxPruneSql`。[sync-architecture.ja.md](sync-architecture.ja.md) の「受信」参照） |
| `sync_capture` | 1 行だけ: `enabled`（接続中は記録する）, `full_pending`（参加時に持っていたものがまだ送り終わっていない） |
| `sync_merging` | マージのトランザクションの中にだけ存在する印の行。記録を止める |
| `sync_applied` | `name`(PK) — マージ済みのクラウドファイル |
| `sync_cursor` | `device`(PK), `seq` — 端末ごとに、すべてをマージし終えている差分の最大番号 |
| `ks_search_pending` | `rowid`(PK) — `search_text` の再計算が必要な記事 |
| `ks_search_awaiting_body` | `id`(PK) — マージが本文の文章なしで挿入した記事。文章が届くか、日次 rebuild が索引するまで検索索引に入れない |
| `ks_search_title_only` | `rowid`(PK), `title` — 日次 rebuild がタイトルだけで索引した記事と、索引したタイトル。文章が届いたときに索引から外して索引し直すためのもの |
| `ks_body_location` | `hash` + `seq` + `count` + `pack`（複合 PK） — クラウドが本文の文章を持つ場所: `count` 個のうちの断片 `seq` が本文ファイル `pack` にある。マージしたファイルとこの端末のアップロードから知る。参加では残し、接続解除で消す |
| `ks_feed_folder_raw` | `feed_id`(PK), `folder_updated_at`, `folder_id` — フィードごとの生のフォルダー割り当てで、`feeds.folder_id` / `folder_updated_at` の正（「feeds」参照）であり、マージが生と生で比べる値、送信が運ぶ値でもある。フィードごとに 1 行で、フィードと一緒に（トリガーで）作られ、既存のフィードの分は `2.sqm` が埋める。`folder_id` は書かれたまま保つので、この端末が行を持たないフォルダーの同一性の別名を指すことがあり（`ks_id_remap` で解決する）、NULL になるのはフォルダーなしか、差分同期以前のファイルの孤立した参照だけである。参加でも接続解除でも残す |
| `ks_id_remap` | `kind` + `old_id`（複合 PK）, `new_id` — 振り直しすべての記録: 行が持っていた id と、移った先の id。`kind` `tag` / `folder`: v2→v3 の振り直し（`domain/TagFolderIdRekey.kt`）と、同期マージによる同一性の正規の id への移動。`feed` / `article`: 同期マージやリダイレクトによる統合が、フィードと、統合されたフィードの各記事を正規の id へ移したもの。マージは同一性の別名すべてについて記録し、他の端末のファイルだけ、または同一性の辺だけが指す別名も含む（フィードの生のフォルダー割り当てがそれを指すことがある）。記録は必ず `domain/IdRemapSql.kt` を通し、移動を足すたびに種類の中で連鎖を畳む（`a → b` の後に `b → c` なら `a → c`・`b → c` が残る。元へ戻す移動では、再び生きた id の項目を消す）ので、引くのは 1 回で済み、旧 id を持つ行は存在しない（`insertIfNameAbsent` と `feeds.isIdTaken` は写される id を使用中として扱う）。書き込みはこの表を通して解決し（上の「id は動くことがあり…」）、同期マージはこの表の移動も同一性の辺として読むので、この端末が離れた id も、移った先の同一性に残る。データベースの外で保持される id もこれに従う——タグ・フォルダー・フィードの移動は `local_settings.json` と `HomeViewModel` に公開され（`domain/IdRemaps.kt`）、記事 id は 1 つずつ解決する（`articles.resolveId`）: [app-architecture.ja.md](app-architecture.ja.md) の「id の振り直し」参照。無期限に保持するので、再適用しても何も変わらない。新規作成 DB では、何かが振り直すまで空 |
| `ks_v2_edge` | `kind` + `v2_id` + `id`（複合 PK）— タグとフォルダーの同一性の辺（`kind` は `tag` / `folder`）: 移行前の id と、それを持つ行が振り直された先の行 id の組。v2→v3 の振り直しが `v2_id` を持つすべての行について書き、マージのたびに（クラウドファイルの辺の表と、クラウドと main の行のうち `v2_id` を持つものの `(v2_id, id)` を）加える。転送ファイルは `folder_v2_edges` / `tag_v2_edges` として運び、capture 有効でマージ用マーカーが無いときに加わった辺は `sync_outbox` にも記録される（トリガー `ks_capture_v2_edge_insert`）。正規の id はその同一性の最小の行 id（[sync-architecture.ja.md](sync-architecture.ja.md) の「タグとフォルダーの同一性」参照） |
| `ks_feed_edge` | `a` + `b`（複合 PK、`WITHOUT ROWID`）— フィードの同一性の辺: ある時点で同じ `url` を持った 2 つのフィード id の組で、書く側が `a < b` に正規化したもの。マージのたびに（main とファイルの間、ファイルの中で気付いた URL の衝突と、転送ファイルの `feed_edges` を）書き、同じホストへの恒久的なリダイレクトが別のフィードの URL に着いたフィード更新も書く（`feeds.recordRedirectEdge`）。転送ファイルは `feed_edges` として運び、capture 有効の間に加わった辺はすべて `sync_outbox` に記録される（トリガー `ks_capture_feed_edge_insert`）——ほかの capture のトリガーと違い、マージの中でも記録する。端末が衝突に気付くかどうかは到着順に左右されるため。正規の id は連結成分のうち（バイト順で）最小の id（[sync-architecture.ja.md](sync-architecture.ja.md) の「フィードと記事の同一性」参照） |

2 つの辺の表はどちらも増えるだけの集合——辺でつながる id は 1 つの同一性——で、削除はせず、参加時にも接続解除時にも
消さない（辺は 2 つの id についての事実であり、接続についてのものではない）。世代の最初のベースは表全体を運び、参加はすべてを送信待ちに加え、差分は outbox に記録された辺を運ぶ（運ぶ生のフォルダー割り当てが別名を指すときは、その別名の連結成分のフォルダーの辺も）。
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
- フィード更新・同期マージの後は `FtsManager.indexMissing()` で**未索引の新記事だけを増分投入**する。ほかの書き手や検索が間に入れるよう、短いトランザクションに分ける。
  全 `'rebuild'` はホットパスでは決して使わない — `O(索引済みテキスト全体)` で重すぎるため。
- 全再構築（`rebuildIndex()` ＝ `'rebuild'`）は日次アイドル pass（`local_settings.lastFtsRebuiltAt` の
  24h ゲート ＋ `ActivityCenter` のアイドル）でのみ行い、増分投入以降に本文が更新されて古くなった既存行を
  作り直す。
- `'rebuild'` はアトミックかつ `busy_timeout` 待ちなので、実行中の検索が 0 件に後退することはない——ただし再構築が
  `busy_timeout` 以内に書き込みロックを手放す場合に限る。それより長く待った検索は `SQLITE_BUSY` で失敗し、
  `ArticleRepository.search` は結果なしを返す（[sync-architecture.ja.md](sync-architecture.ja.md) の「FTS5 の扱い」を参照）。

**起動時に、テーブルが無ければ作成し、未登録の記事を補完する。** デスクトップはウィンドウを開く前にテーブルを作り
（`FtsManager.createTable()`）、補完はバックグラウンドで行う（`backfillSearchIndex()`）。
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
`LIKE '%語%'` で照合する（`data/local/FtsSearch.kt`）。そうした語のみのクエリはランクを持たないため、結果は
`published_at DESC` で、`SEARCH_FALLBACK_RESULT_LIMIT`（200）で上限を切る。3 文字以上の語が混在するクエリは
`articles_fts MATCH`（ランク順）を実行し、短い語は追加の `LIKE` フィルタとして AND で効かせる。

**検索は選択中の `ArticleFilter` でスコープされる。** `FtsSearch.search(rawQuery, scope)` は `articleScopeSql` の `WHERE`
フラグメントを付加し、そのフィルタに対応する `articles.sq` の一覧クエリが表示するのと行単位で同じ集合にする（非対称性も
含めて——[app-architecture.ja.md](app-architecture.ja.md) の「`ArticleFilter` から独立した検索」参照。`HomeViewModel` が
どのスコープを渡すかもそこにある）。スコープは `EXISTS (...)` の述語で、いくつのフィードにまたがってもバインドパラメータは
最大 1 個で済み、`SEARCH_FALLBACK_RESULT_LIMIT` はスコープの内側に適用されるので、無関係なフィードのヒットが上限を埋める
ことはない。

## local_settings.json（keryx.db 外・非同期）

保存先: アプリデータディレクトリ直下（`AppDirs.appDataDir()`。macOS: `~/Library/Application Support/Keryx`）。
セットアップ完了判定 = ファイル存在。そのため、セットアップが完了するまでは何も書かない。それまでの変更（テーマやウィンドウの大きさなど）は
メモリに置き、このファイルを作る唯一の呼び出しである `SettingsRepository.completeSetup()` がまとめて書く。保存はそのつど
`local_settings.json.part` に書いてからファイルへ置き換えるので、途中で失敗しても以前の設定が残る（ファイルが無かったなら、無いまま）。

| キー | 型 | デフォルト |
| --- | --- | --- |
| `themeMode` | string | "system" |
| `fontSizeScale` | number | 1.0 |
| `refreshIntervalMinutes` | int | 30 |
| `startMinimized` | boolean | false |
| `cloudStorageType` | string\|null（`"dropbox"` / `"google_drive"` / `"onedrive"` / `"nextcloud"` / null=ローカルのみ。`CloudStorageType.id`） | null |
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
削除は行の物理削除ではなく**論理削除**（`articles.deleted_at` / `deleted_updated_at` を刻み、`deleted_cached_at` を記録する）で、削除が
クラウドから復活せず同期マージで伝播する。古いトゥームストーンの物理回収は将来対応。削除された
記事の本文は、ローカルの行にもクラウドにも残る（[sync-architecture.ja.md](sync-architecture.ja.md) の「本文」）。

キャッシュ削除は、起動時の同期とフィード更新の**後**に行う。クラウドプロバイダーに接続している間は、その起動の同期が、
いまの接続で受信を終えたときだけ行う（`SyncRepository.completedReceives`。その後の送信の成否は問わない。保留・停止された同期は
数えない）。保持期間より長く使われていなかった端末には古い `cached_at` と、場合によっては古い `cache_retention_days`
しかなく、それで判断すると、ほかの端末にはまだ見えている記事をすべての端末から削除してしまうためである。見送ったときは
`lastCacheCleanupAt` を変えず、次の起動でやり直す。この確認から削除までの間は接続を変えられない
（`SyncRepository.withConnectionHeld`）ので、ある接続で受信したことを根拠に、別の接続のもとで削除することはない。未接続なら常に行う。そこで削除した記事は、別の端末がより後の日に見ていたことが同期で分かれば、再び表示される。削除したときは、既読状態と同じく遅延同期を
要求する。

キャッシュ削除は `cached_at`（その記事がフィード内に最後に見えた時刻）の日（UTC）で判断する。記事は、その日から
`cache_retention_days` 日が丸ごと過ぎると期限切れになるので、設定より最大 1 日長く残る。同期が `cached_at` の変化を運ぶのは
日付が変わったときだけなので、端末間で一致するのは日であって時刻ではない。日で判断すれば、同じ日の値を持つすべての端末で、
保持期間が同じで時計が合っていれば、記事は同時に期限切れになる。スター付きと最新 10 件の保護は変わらない。

## favicon・サムネイル

画像バイナリは DB に持たず URL のみ保持（同期対象外）。favicon は Coil3 の `AsyncImage` で表示するが、記事サムネイル（`thumbnail_url`）の表示は α では省略している。
