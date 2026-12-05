# エラー設計

[English](error-design.md)

## 設計方針

- **例外は「予期しないエラー」、`Result` 型は「予期されるエラー」**という使い分け。
- ネットワーク・同期エラーは頻繁に起きうるため、ユーザーへの通知は控えめ（通知センター + インライン表現）。
- UI 層へは ViewModel の `StateFlow` 経由で伝達する（Compose の `mutableStateOf` は使わない。Compose 以外の UI からは購読できないため）。
- **「まれ」は対処しない理由にならない。** 到達しうる失敗経路と並行処理のインターリーブは、どれほど起きにくくてもすべて設計で扱う。
  「まず起きない」失敗は、いつか起きる。レースは構造で塞ぎ（ロック、アトミックな書き込みや条件付きの書き込み、トランザクション、
  latest-wins のトークン）、時間窓を狭めるだけで済ませない。後述の best-effort のアクセスは、失敗がまれだからではなく、そこに書いた
  基準（失敗したときの代償）で選んでいる。

## 例外 vs Result 型

| ケース | 扱い |
| --- | --- |
| ネットワークエラー・タイムアウト | Result 型 |
| 同期の競合・リトライ失敗 | Result 型 |
| フィード URL が無効 | Result 型 |
| DB アクセス失敗・プログラムのバグ | 例外 |

**最後の行の文書化された例外: best-effort の書き込み・読み取り。** 見た目だけのもの、または派生的なものに
しか使われず、次の通常の実行かユーザーの次の操作で再試行される DB アクセスは、例外を投げず、ログ（`Log.warn`）に残して処理を
続ける。投げると周囲の処理までキャンセルされ、そのアクセス自体の価値より多くを失うためである。現在
該当するのは次のとおり。

- フィード更新の最後に行う favicon の書き込み（`FeedRepository.applyFavicon`）。失敗すると、そのフィードは
  favicon がないままで、「favicon が見つからなかった」という記録も付かない。次の更新でもう一度探して
  保存する。例外を伝播させると、取得済みでまだ反映していないフィードを含めて、更新全体がキャンセルされる。
- FTS の検索クエリ（`ArticleRepository.search`）。インデックスが失敗したときは、エラーではなく検索結果なしを返す。
- クラウド同期設定タブの「最終同期時刻」の読み取り（`CloudSyncController`）。UI の状態にしか使わない。
- 購読直後の検索インデックスへの追いつき（`FeedRepository.subscribeFeedTracked` の `indexMissing()`）。
  フィードと記事はすでに保存済みで、次の `indexMissing()` が索引に入れる。失敗を伝播させると、成功した
  購読が呼び出し元にはエラーとして見えてしまう。
- Apple SDK の検索インデックスの準備（`KeryxSdk.start` の `createTable()` と `prepareSearchIndex()`）。
  失敗しても、次の起動か更新がテーブルを作り直して補完するまで、検索に欠ける行が出るだけである。
  `start` から伝播させると、「データベースが新しすぎる」画面として表示されてしまう。
- 選択した記事の本文の読み込み（`HomeViewModel.applyHydratedSelection`）。失敗したとき（読み込みの接続が
  `busy_timeout` を待ち切った場合など）は、選択した記事の見出しを本文なしで表示する（`ReaderContent.Header`）。
  記事一覧・ツールバー・リーダーはすべてその記事のままで、選び直せば読み込みを再試行する。伝播させると、
  Android と Apple ではアプリが終了し、デスクトップでは新しい選択の下に前の記事がリーダーに残ってしまう。
- リーダーのページャーによる、ページの本文の読み込み（`ArticleContentCache.request`。表示中のページの前後の
  ページの本文を読み込む）。失敗したとき（読み込みの接続が `busy_timeout` を待ち切った場合など）は、そのページは
  本文なしのままで、そのページへの次の要求（ページの再表示や選択の移動）が読み込みを再試行する。伝播させると、
  読み込みのコルーチンから例外が漏れ、Android と Apple ではアプリが終了してしまう。
- 起動時の、前回選択していた記事の復元（`HomeViewModel` の構築時）。失敗したときは、何も保存されていなかった
  ものとして記事を復元しない。本文の読み込みに失敗した選択も次の起動のために保存されるので、毎回失敗する読み込み
  （Android の `CursorWindow` に収まらない大きな行など）だと、伝播させれば起動のたびに ViewModel の生成が例外で
  失敗し、Home が開かなくなってしまう。
- この ViewModel が削除したのに一覧にまだ表示されている項目の、生存チェック（`DeletedItemFallback`。
  `HomeViewModel` が `getFeedById` / `getTagById` / `getFolderById` で配線する）。一覧がまだ項目を表示している
  ときに削除の切り替えが要求された時点と、項目をまだ含む一覧の値が届くたびに走る。つまり別の書き込みの直後や
  同期マージの最中で書き込みロックが握られていそうなときに走るので、
  `busy_timeout` を待ち切ることがある。失敗したときは「生きていない」とみなし、選択のフォールバックを
  保留したままにして、次に届く一覧の値で決める。伝播させると、Android と Apple ではアプリが終了する。
  一覧に表示されなくなったタグ/フォルダー/フィードは、公開済みの振り直しマップが古い可能性があるうちは消えたものと
  みなさない（マージはコミット後にしかマップを公開せず、その間に別の書き込みが一覧を振り直し後の行で
  再実行しうる）。まず `ks_id_remap` を読み直し（`HomeViewModel.catchUpIdRemapFromDb`）、それでも説明が
  つかない不在だけをフォールバックする。その不在は、読み直しのきっかけになった一覧の値で判断し、その間に届いた
  より新しい値では判断しない（新しい値は、読み直しが拾えなかった後続の振り直しを映していることがある）。
  そうした新しい値には、改めて読み直しを行う。読み直しの失敗も同様に「未決」とし、次の一覧の値で再び判断する。
  Compose と SwiftUI のインライン名前変更も、行が消えたときに編集を終える前に同じ読み直しを行い、通知の
  「フィードを表示」（両 UI 共通の `HomeViewModel.showFeedDetail`）もフィードを選ぶ前に行う。どの一覧・ピン・選択からも
  見つからなくなった記事は、フィードのマージが別の id へ移したのではないかをデータベースに尋ねる前に捨てない
  （`ArticleRepository.movedArticleIds`。見つからなかったと判断したチェックと同じ書き込みキューの後ろで読む）。
  移っていた記事は新しい id へ付け替える（`HomeViewModel.remapHeldArticleIds`）。記事の振り直しは全体としては公開しないためである。
- マージが行ったタグ/フォルダー/フィード id の振り直しを公開するための、`ks_id_remap` の読み取り
  （`DeltaSync.publishIdRemapsAfterCommit` → `IdRemaps.publishFromDb`。リフレッシュのリダイレクトによるマージのあとは
  `FeedRepository.publishIdRemapsAfterMerge`。こちらは一覧への通知を `finally` で行うので、公開が失敗・キャンセルされても
  一覧は更新される）。マージのコミット直後に走るので、
  別の書き込みロックの背後で `busy_timeout` を待ち切ることがあり、結果が使われる先もデータベースの外で保持される
  id（選択・展開状態・`local_settings.json`）だけである。失敗したときはログに残して先へ進む。タグ/フォルダー/フィード/記事の id を
  受け取る書き込みはすべて、古い id を同じ文の中で自分で解決するし、次のマージの公開か次の起動の読み取りで保持側も
  追いつく。伝播させると、コミット済みのマージが失敗した同期になってしまう（ローカルの不具合なのにリセットを促す
  ことにもなる）。
  同じ読み取りは起動時にもバックグラウンドで 1 度走る（`IdRemaps` の初回読み込み。公開と同じロックを取る）。
  UI スレッドが通るコンストラクターの中で走らせてはならないためである。そこでの失敗はログに残し、マップは空のまま
  `loaded` の gate だけは開くので、永遠に待つものは出ない。移動済みの id で保存されていたタグ/フォルダーの選択は、
  項目が無くなった場合と同じように「すべてのフィード」へ戻り（フィードの選択は代わりにデータベースから解決するので、影響しない）、次の公開か次の起動で保持側が追いつく。伝播させると、
  保持側が無くても困らない読み取りのために Android と Apple ではアプリが終了してしまう。
- `local_settings.json` の保存（`SettingsRepository.saveLoggingFailure`。`saveLocalSettings` / `mutateLocalSettings`
  の裏で動くバックグラウンドの書き込み側と、id の振り直しの書き換えの書き込み）。これはデータベースではなくファイルで、
  待っているものもない。UI と `getLocalSettings` が読むメモリ上の値はすでに更新済みなのでアプリはそのまま正しく動くし、
  次の保存が最新の値をもう一度書く。失敗はログに残して書き込み側は続行する——例外を外へ出すと書き込みのループが
  終わり、以後どの保存もディスクに届かなくなる。失敗の代償は、次の保存が上書きしなかった変更が、どの保存も成功しないまま
  プロセスが終わったときに失われることだけである。耐久性が要るのでセットアップ完了とシャットダウンフックが呼ぶ
  `SettingsRepository.flush` はベストエフォートではなく、失敗は呼び出し元に届く。
- 長い保留の警告のための「最終同期」の読み取り（`SyncRepository.warnIfDeferredLong` の `lastSyncedAt()`）。保留を
  記録している間、保留のロックの内側で実行され、`NotificationText.SyncDeferredLong` を出すかどうかを決めるだけである。
  失敗はログに残して警告を出さずに続行し、次の保留で再判定される。例外を伝播させると、保留の記録と、同期を再開する
  待機ジョブの起動を壊してしまう。

これ以外の DB アクセスは従来どおり例外を伝播させる。新しい best-effort のアクセスは、理由とともにこの一覧に追加する。
（ユーザーが始めた操作——OPML の import や export——が失敗した場合は、この例外に当たらない。握りつぶさず、その操作の
失敗としてユーザーに知らせる。）

## ローカル書き込みの失敗

「DB アクセスの失敗 → 例外」に対する、文書化されたもう 1 つの例外。UI が引き渡してすぐに戻るローカル書き込みが対象である。
呼び出し元のスレッドを離れた書き込みには、例外を投げ返す相手がもういない。投げれば Android と Apple ではアプリが終了し、
デスクトップでは変更が黙って失われる。そのため、次の書き込みだけは（キャンセルを除いて）捕捉して通知する。

- フィード一覧の操作——タグ・フォルダの作成・名前変更・削除、タグの付け外し、フィードの移動、フォルダの並べ替え、購読解除、
  フィード名の変更（`presentation/home/SerialWriteQueue`）
- 既読・スターの変更——記事の選択、既読・未読、スター・スター解除、すべて既読（`HomeViewModel.launchArticleWrite`）
- グローバル設定（`SettingsRepository.setGlobal`。表示は `PreferencesController`）

どれも `domain/LocalWriteFailureReporter.runLocalWrite` を通して実行する。失敗はスタックトレース付きで `Log.error` に残し、
分類ごとにまとめた `ERROR` を 1 件、`NotificationText.LocalWriteFailed(kind)` として通知センターに出す。次のアクションは、
その分類の説明を開く `ShowInfoDialog` である。分類は失敗の原因になった SQLite のリザルトコードで決め
（`platform/LocalWriteFailure.kt` の `localWriteFailureKind`。プラットフォームごとに `actual` がある）、メッセージの文字列は
使わない。`BUSY`（`SQLITE_BUSY`/`SQLITE_LOCKED`——もう一度試す）、`DISK_FULL`（`SQLITE_FULL`——空き容量を増やす）、
`OTHER`（それ以外。SQLite のコードがない失敗も含む——アプリを再起動する）の 3 つ。Android の Snackbar と iOS のトーストは、
ほかの `ERROR` と同じようにこれを知らせる。

そのうえで、書き込みに先回りして画面に出していた状態を DB の値に戻し、データと表示を一致させる。ただし、同じ項目にその後
ユーザーが操作していれば、その新しい操作の結果に任せる。

- **既読・スター**: 記事のピン・選択・既読/スターの intent を、書き込みキューの後ろで読み直した DB の値に戻す。対象は、
  最新の既読（またはスター）の書き込みがまだ失敗したものである記事だけ。ピンは外さずに値を入れ替えるので、行が一覧から
  消えることはない。表示されなくなった記事（削除済みで、スターなし）はピンを外す。[app-architecture.ja.md](app-architecture.ja.md) の
  「楽観的な既読/スターピン留め」を参照。
- **フィード一覧**: フォルダやタグの削除と、フィードの購読解除が画面を変える（選択を「すべて」に戻し、それに伴って
  開いている記事を閉じ、フォルダやタグの折りたたみ・展開の状態を消す）のは、書き込みが成功し、フィード一覧から項目が
  消えた後だけ。そのため、失敗してもどれも元のまま変わらない。フィード行からのタグ・フォルダの作成は 1 つの
  トランザクション（`TagRepository.createTagAndAttach`、`FolderRepository.createFolderAndMoveFeed`）なので、失敗しても
  片方だけが残ることはない。ほかの操作は、書き込みより先に画面を変えていない。
- **グローバル設定**: `PreferencesController` は保存されている値を表示し直す。ただし、その後同じ設定が変更されていれば
  戻さない。保存されている値の読み直しも失敗したときは、設定の書き込み側で読み直しを繰り返す
  （`SettingsRepository.retryOnWriter`。最初は 1 秒待ち、倍にしながら最大 30 秒）。読めた時点か、同じ設定がより新しく
  変更された時点でやめるので、保存されなかった値が表示されたまま残ることはない。

## エラー型（`core/KeryxException.kt`, `core/Result.kt`）

```kotlin
sealed interface Result<out T> {
    data class Ok<out T>(val value: T) : Result<T>
    data class Err(val exception: KeryxException) : Result<Nothing>
}

sealed class KeryxException(message: String) : Exception(message) {
    val messageText: String get() = message ?: this::class.simpleName.orEmpty() // Throwable.message は nullable
}
```

主なサブクラス。多くは先頭に `message: String` を取る（以下では省略）: `FeedFetchException(statusCode, noResponse)`,
`FeedParseException`, `FeedNotFoundException(isGone)`, `CloudAuthException`, `CloudStorageException`（と、その
サブクラスで、クラウドストレージの空き容量が足りないことを表す `CloudStorageFullException`）,
`CloudDataIncompatibleException`。一部は `message` を一切取らず固定メッセージを持つ:
`FeedDiscoveryException(candidates)`（"Feed links found on page"）、`FeedTimeoutException`
（"Feed request timed out"）、`SyncConflictException`（"Sync conflict detected"）、
`SchemaVersionException(localVersion, cloudVersion)`。`UpdateException(stage, message)` だけは例外的に、
`message` が他の引数より*後*に来る。`NextcloudServerException(problem, message)`（サインイン前に拒否された
Nextcloud サーバーのアドレス）も同様に `NextcloudServerProblem` を先に取る。問題ごとに専用の `ErrorKind`
（`NEXTCLOUD_HTTPS_REQUIRED`・`NEXTCLOUD_NOT_FOUND`・`NEXTCLOUD_UNREACHABLE`）があり、サーバーのダイアログに表示する。

「不正なフィード URL」専用の例外は存在しない——購読処理は URL の構文を検証してからフェッチするわけでは
ないため、不正または非対応の URL は他のフェッチエラーと同様、フェッチ自体が失敗した際に
`FeedFetchException` として表面化する。

補助拡張: `isOk` / `isErr` / `valueOrNull` / `valueOrElse`（早期 return 付きの取り出し）/ `errorOrNull` / `fold` / `onOk` / `onErr` / `map`。

## 層ごとの処理

- **DataSource 層**: Ktor / SQLite の例外を `KeryxException` サブクラスへ変換する。上位に生の例外を漏らさない。
  - `FeedFetcher`: 304 / 301・308（恒久リダイレクト、URL 更新）/ 302・303・307（一時）/ 410 / 404 /
    4xx / タイムアウト（定数回リトライ）を判別。HTML ページなら `FeedDiscovery` で候補を探し
    `FeedDiscoveryException` を返す。最大 5 回のリダイレクトループガードあり。
  - `DropboxStorage`: 401/403 → `CloudAuthException`、409（upload）→ `SyncConflictException`、
    409 `path/not_found`（get_metadata）→ 存在しない、を判別。
  - **流量制限（全プロバイダー共通）**（`data/cloud/CloudStorage.kt`）: 429、`Retry-After` を伴う 503（OneDrive と
    Nextcloud の流量制限の返し方）、および `error.errors[].reason` が `userRateLimitExceeded` / `rateLimitExceeded` の
    Google Drive の 403——これを認証エラーとして扱うと、ユーザーに再接続を促してしまう——は、それ自体の失敗ではなく
    流量制限として扱う。すべてのストレージ操作が通る `withCloudCredential` が、`Retry-After`（秒数の形式）か、
    なければ 1 秒・2 秒・4 秒に最大 0.5 秒のジッターを足した時間だけ待ってから、操作を最初からやり直す。回数は最大
    `CLOUD_RATE_LIMIT_MAX_RETRIES`（3）回、1 回の待ちは最大 `CLOUD_RATE_LIMIT_MAX_WAIT_MS`（30 秒）で、同期が mutex
    を長く握らないようにしている。流量制限を受けたリクエストは実行されておらず、どの操作も最初からやり直して安全で
    ある。諦めたときの失敗は素の `CloudStorageException` になる。流量制限の印（`CloudRateLimitedException`）は
    `data/cloud` の外に出ないので、そのための `ErrorKind` はない——ストレージエラーの「後でもう一度お試しください」が
    そのまま正しい次の行動になる。
  - **読み取りの一時的な失敗（全プロバイダー共通）**: 接続の途切れやタイムアウト（`IOException`。Ktor のエンジンも
    Apple のエンジンもこれを投げる）、408、500、502、504、`Retry-After` のない 503。`withCloudCredential` は
    **読み取り**（`download`、`downloadListed`、`metadata`、`list`、`authenticate`）を、1 秒、2 秒（それぞれ最大 0.5 秒の
    ジッター付き）待ってからやり直す。回数は最大 `CLOUD_TRANSIENT_MAX_RETRIES`（2）回で、しかも、失敗した試行とその
    あとの待ち時間の合計が `CLOUD_TRANSIENT_RETRY_BUDGET_MS`（10 秒。接続タイムアウトと同じ）に収まる間だけ。やり直しが
    役に立つのはすぐに起きる失敗だけで、10 秒の接続タイムアウトや 60 秒のリクエストタイムアウトに達した試行はやり直さない。
    始まったやり直しはこの上限で打ち切らず、通常のタイムアウトに従う（やり直した大きなダウンロードが完了できるように）。
    そのため、失敗する読み取りが報告され、同期の mutex を手放すのは、1 回の試行の最悪の場合より最大 10 秒ほど遅くなる。
    すぐに失敗したあとのやり直しがリクエストタイムアウトに達した場合で、60 秒ではなく約 70 秒になる。流量制限の
    待ち時間はこの上限に数えない。**書き込み**はこの方法ではやり直さない。タイムアウトや
    5xx になった書き込みは、サーバーですでに実行されているかもしれず、やり直すと自分の書き込みを別の端末の書き込みと
    取り違えるおそれがある（rev 付きのポインター書き込みなら、自分の新しい rev を見てしまう）。書き込みのやり直しは、
    これまでどおり次の同期に任せる。読み取りが諦めたとき、および書き込みでは、失敗は素の `CloudStorageException` に
    なる。一時的な失敗の印（`CloudTransientException`）は `data/cloud` の外に出ない。流量制限のやり直しとは回数を
    別に数える。
  - **クラウドストレージの容量不足（全プロバイダー共通）** → `CloudStorageFullException`（`ErrorKind.CLOUD_STORAGE_FULL`。
    文言は空きを作るよう案内する）: reason が `storageQuotaExceeded` の Google Drive の 403（そのままでは認証エラーと
    して扱われてしまう）、Dropbox の 409 `path/insufficient_space`、OneDrive（`quotaLimitReached`）と Nextcloud の
    507。Dropbox は書き込みのガードに負けたときも同じ 409 を返すが、容量不足を `SyncConflictException` にしては
    ならない: 送信は `create` の conflict を「同じファイルがすでにある」と受け取るので、クラウドに届いていない変更を
    コミットし、outbox から消してしまう。待っても空きは増えないので、操作の中ではやり直さない。
  - `DatabaseMerger.merge` はマージ失敗を SQLite の**エラーコード**（`SQLiteException.resultCode`。
    メッセージ文字列ではない）から分類する:
    - → `CloudDataIncompatibleException`：クラウドが原因だと確かめられた場合に限る。破損ファイル（ダウンロードした
      ファイルの `quick_check` が壊れていると判定した場合）、クラウドの行による制約違反（ローカル DB を原因から
      除外できた場合 — ドライバが拡張リザルトコードで UNIQUE・PRIMARY KEY・NOT NULL の違反と報告したとき（ローカル
      DB の既存の行が原因になり得ない種類なので、以下のチェックはどちらも行わない。desktop と Apple に限り、Android
      のドライバは拡張コードを公開しない）、その外部キーチェックが綺麗なとき、または同じトランザクションで外部キーを
      遅延させて失敗した文から再実行し、外部キー以外の制約がなお失敗するか新しい外部キー違反が現れたとき）、
      ダウンロードしたファイルをアプリのスキーマへ移行する途中の制約違反（この段階はダウンロードしたファイルにしか
      触れず、ローカル DB に触れない）、または外部・レガシースキーマ（`validateSchema` がダウンロードしたファイルとアプリのスキーマの不一致を確認できた場合）。したがって
      ローカルの孤児行が、クラウド由来の違反を隠すことはない。
    - → そのまま変更せず再送出：一時的な失敗、アプリのバグ、破損したローカル DB、ローカル DB に元からあった
      外部キー違反による失敗、またはこれらのチェックで確定できなかったもの。
    - 詳細な判定表は [sync-architecture.ja.md](sync-architecture.ja.md) の「マージ失敗の分類」を参照。
- **Repository 層**: `Result` を受けてビジネスロジック（リトライ等）を適用。
- **ViewModel 層**: `Result` を UI 状態へ変換。
- **UI 層**: `ui/i18n/ErrorMessages.kt` の `userMessage(KeryxException)` は `KeryxException` を
  インライン表示用（購読追加時のエラーテキストなど）のメッセージ `String` にローカライズするだけで、
  通知センターへは流さない。変換は `core/NotificationText.kt` の `ErrorKind` を経由する——
  `KeryxException.errorKind` が例外型 → 種別の唯一の対応表で、Apple アプリとも共有する——種別のローカライズは
  `errorMessage(ErrorKind)` が行う。通知センターへのエントリは、Repository 層が別途生成する（後述）。

**共有コードはローカライズ済みの文章を持たない。** UI が表示するものはすべて、`:shared` からデータとして出ていく——
`ErrorKind`、または `NotificationText`（どのメッセージか + その引数）——各 UI が自分のリソースでローカライズする：
Compose アプリは `ui/i18n/`（`notificationText` / `resolveNotificationText` / `infoDialogText` / `errorMessage`）、
SwiftUI アプリは String Catalog で。唯一の例外は新着記事の OS 通知で、UI のないバックグラウンド処理から出すため、
その文言は各 UI が実装する `NotificationMessages` インターフェース（`newArticles(count)` のみ）から取得する。

## エラーメッセージの文言

エラーメッセージは、ユーザーが行き詰まった状態から抜け出すためのもの。実装を何も知らない人に向けて書く。
インラインのエラー、ダイアログ、通知センター、スナックバー／トースト、ツールチップなど、ユーザーが目にする
すべてのエラー文言に、両方のロケール・両方の UI で適用する。

- **なぜ起きたか、次に何をすればよいかを簡潔に書く。** 「Sign-in expired — reconnect in Settings」
  （`home_sync_auth_failed`）や「Check your internet connection and try again.」
  （`apple_update_check_failed_offline`）が手本。
- **失敗したことだけを伝えるメッセージは禁止。** 「インポートに失敗しました」「〜できません」
  「エラーが発生しました」では、ユーザーは何をすればよいかわからない。ただし、後述の「次にやることの省略」に
  当てはまる場合は除く。
- **原因がわからなくても、次の行動は示す**（時間をおいて再試行する、接続を確認する、URL を確認する）。
- **技術的な詳細は出さない。** HTTP ステータスコード、例外のクラス名、例外の生のテキスト
  （`messageText`、`localizedDescription`）は画面に出さず、ログに残す。
- **メッセージは隣にある操作と合わせて判断する。** 「再接続」ボタン、通知の次のアクション（後述）、
  関連する設定へのリンクが「何をすればよいか」を担うなら、文言自体は短くてよい。
- **種別は理由を説明できる粒度にする。** 次の行動が異なる原因を 1 つの `ErrorKind` / `NotificationText`
  にまとめると、UI は理由を説明できない。文言を曖昧にするのではなく、種別を分ける。
- **次にやることの省略。** 次にやることを省略してよいのは、次の**両方**を満たすときだけ。次にやることが
  明確である——メッセージを読めば、ユーザーが何をすればよいかが自明（「接続できません」なら接続を
  確認する）——、**かつ**、それを書くスペースがない——表示領域が狭く、そのメッセージが出る最も狭い場所で
  入らないことを確かめる。「短いほうが読みやすい」は、スペースがない理由にならない。省略しても、文言が
  なくても失敗したとわかること（警告アイコンなど）、説明と次にやることが通知センターなど別の場所で
  見られることは守る。現在の例外は次のとおり。
  - `home_refresh_failed`（「接続できません」）: iOS の下部バーの更新状況（`RefreshStatusLabel`）は
    自分の幅を要求する。次にやることを含む以前の文言は、ja が標準サイズで約 290pt（xLarge で約 334pt）、
    en が xLarge で約 296pt あり、最も狭い場所である iPad mini の記事一覧の列（約 279pt）に収まらなかった。
    この文言は、端末がオフラインなのかフィードのサーバーが停止しているのかを断定しない。更新が「到達不能」と
    判定されるのはタイムアウトと無応答だけ（`isUnreachable`）で、1 つのフィードのサーバーがタイムアウト
    した場合も、オフラインのときと同じに見えるため。接続を確認することは自明で、警告アイコンが失敗を示し、
    詳しい説明は通知センター（`notification_refresh_failed_detail`）にある。

  新しい例外は、理由を添えてこの一覧に追加し、そのキーには各ロケールの `strings.xml` に、そのファイルの
  言語で、ここを指す簡潔なコメントを付ける。

メッセージではない状態ラベル（通知のレベルを表す「エラー」など）は対象外。

## 通知センター（`domain/NotificationCenter`）

- 通知センター（履歴・手動で消す）を主とする。デスクトップには**アプリ内スナックバーが無い**——
  確認はインライン表現で行う（コピーは操作元の✓、OPML はボタン近くの結果テキスト、購読は一覧出現＋
  ダイアログ内表示）。
- OPML のインライン表示はどの経路にも適用される: ファイルメニューのインポート／エクスポートは設定 ▸ データを開いて
  そこで実行され、タブ自身のボタンと同じスピナーと結果テキストが出る（`presentation/settings/OpmlTransferController` が
  busy と結果を共有する）。設定を閉じた後に終わった結果は、次にデータタブを開いたとき 1 回だけ表示される。
- **記事 URL のコピーの確認。** ボタン・キーボードショートカット・メニューバー・記事行のコンテキストメニューのどの経路から
  コピーしても、コピーした記事がリーダーに表示中の記事であれば、リーダーのコピーボタンに ✓ を表示する。コピーにアプリ自身の
  確認も要るかどうかは、両 UI とも共有の `articleUrlCopyPlan`（`confirmInApp`）が決め、各 UI はそれを 1 つのコピー処理
  （Compose は `ui/home/ArticleUrlCopier.kt`、SwiftUI は `ArticleUrlCopy.perform` 経由の `HomeObservable.copyArticleUrl`）で
  実行する。この判断と実行はリーダーではなくコピー処理が担うので、どの経路のコピーにも同じ判断が適用される——リーダーが画面に
  無いときや、リーダーが表示しているのとは別の行をコピーしたときも含む。[external-spec.ja.md](external-spec.ja.md#複数の経路から実行できる操作) の「複数の経路から実行できる操作」を参照。
  プラットフォームごとには次のとおり:
  - **デスクトップ（Compose アプリ）:** ✓ が確認で、それ以外は何も出さない。コンテキストメニューは開くときに行を選択するので、
    コピーした記事はリーダーに表示中の記事である。
  - **Android:** API 33 未満では、どのコピーでも M3 の `Snackbar`（「URL をコピーしました」）も表示する。コピー 1 回につき 1 つで、
    表示時間は M3 の標準（Short）。上記の「スナックバーが無い」に対するプラットフォーム固有の唯一の例外である。API 33 以降は
    OS 側がクリップボードコピーの確認を表示するため、Snackbar を出すとそれと重複してしまう（`platform/PlatformOs.kt` の
    `platformShowsOwnCopyConfirmation`）。Android における Snackbar のもう一つの用途は `ui/home/HomeScreen.kt` の
    `ForegroundAlertSnackbar`（後述）。
  - **iOS（SwiftUI アプリ）:** iOS はクリップボードコピーの確認を OS 側で表示せず、リーダーの ✓ も画面に無いことが多い
    （長押しした行は選択されず、iPhone 幅ではリーダーが表示されない）ため、どのコピーでも画面下部に一時的なトースト
    （「URL をコピーしました」）を約 2 秒表示し（下端に新着ピルが出ているときはその上に出す）、VoiceOver で 1 回読み上げる。
  - **macOS（SwiftUI アプリ）:** デスクトップの規約どおり、トーストは出さず ✓ で確認する。リーダーが表示していない記事の
    コピー（キーボードや VoiceOver から開いたコンテキストメニューは行を選択しない）は、代わりに VoiceOver で読み上げる。
- 履歴はセッション中のみ保持（DB 保存なし）。記録するのは「後から見返す価値がある内容」に限る:
  エラー・警告に加え、`INFO` は新バージョンの通知のみ。**新着記事は通知センターには記録しない**
  （`NewArticleNotifier` は OS 通知（トレイ）にのみ流す）——記事一覧と未読バッジという永続的な手段で
  既に把握できるため。この OS 通知は、手動の更新（「すべて更新」、引っ張って更新）では常に発火し（すでに走っていた自動の更新に相乗りした場合も、
  `RefreshCycleRunner.joinAutomaticCycle` によりその更新の通知、または抑止していた通知を出す）、
  自動の更新（起動時、定期ループ、Android の `FeedRefreshWorker`、iOS のバックグラウンド更新）では
  アプリが前面にない間だけ発火する（`domain/AppForeground` を `RefreshCycleRunner` が確認する）——
  アプリを見ているユーザーには新着が届く様子が既に見えており、頼んでいない更新のために割り込む価値は
  ないため（[external-spec.ja.md](external-spec.ja.md) §9 の「更新のフィードバック」を参照）。いずれの場合も
  共有ゲート `NewArticleNotifier.notifyIfEnabled`（新着件数 > 0 かつ `notificationEnabled` 設定）を経由する。
- **入口は、フィード一覧の下端の行で、常に表示する。** 行には通知センターの名前と、通知があるときは
  件数を表示する。0 件のときは件数を出さず、開くと「通知はありません」と表示する。件数は、フィード行の
  ような素の数字ではなく、ドロワーボタンと同じ赤いピルのバッジで表示する。これで、未読数の一つと
  見間違えないようにする。ベルのアイコンは、最も重い通知のレベルの色にする（警告とエラーは error 色、
  新バージョンのお知らせだけなら accent 色。共有の `presentation/home/NotificationSeverity.kt` の
  `notificationBellTone` で決める）。ただし Compose の行がキーボードフォーカスでハイライトされている
  間は、ベルはハイライトのコンテンツ色になる。選択背景の上では重大度の色がコントラストを保てないため
  である。警告やエラーがあるときは、そのレベルも行の名前と件数と一緒に読み上げる
  （Compose はボタンの状態の説明として伝え、状態の説明を読み上げに渡さない desktop のアクセシビリティの
  ブリッジのために、desktop ではボタンの読み上げ名にも行の名前・件数と一緒に入れる。SwiftUI はまとめた要素の中のベルの
  ラベルとして伝える）。重大度を
  色だけで伝えないためである。行を押すと、行の上に
  一覧を開く。Android ではボトムシート、iPhone の狭い幅ではシートになる。行の実装は、Compose が
  `ui/home/NotificationCenterRow.kt`、SwiftUI が `NotificationCenterRow.swift` にある。履歴はほとんどの
  時間空なので、ツールバーの枠は使わない。また、出たり消えたりせず同じ場所にあるので、上のフィード一覧の
  高さも変わらない。フィード一覧がドロワーになる幅（Compose の狭い幅）では、ドロワーを開くボタンに件数を
  バッジで表示する。記事一覧と `ArticleDetailPane` には入口を置かない。正確な規則は `ui-guidelines`
  スキルを参照。
- バックグラウンド更新中の警告は UI コンテキストが無いため通知センターにのみ記録し、
  **OS 通知には出さない**（OS 通知は新着記事専用。上記参照）。そのため Android では
  `ForegroundAlertSnackbar`（`ui/home/HomeScreen.kt`）が、`WARNING`/`ERROR` の発生時点で
  Snackbar によっても通知する: 下端の行（またはドロワーボタンのバッジ）だけでは「それを既に見ているユーザー」にしか
  届かず、これらのアラートは `runAndroidStartupTasks` や `FeedRefreshWorker` が非同期に積むため。
  `INFO` は対象外（新バージョン通知はアラートではない）。詳細:
  - 提示済みの判定は `core/AppNotification.kt` の `AlertKey`（レベル + テキスト + アクション）を
    キーにする。通知 id は `NotificationCenter.addCoalescing` が再発のたびに振り直すため使えない
    — 恒久的に失敗し続ける同期が、バックグラウンド試行のたびではなく一度だけ通知されるようにする。
    重複排除と提示済み判定は同じヘルパを通すので、両者が食い違うことはない。
  - collector はウィンドウが実際に OS フォーカスを持っているかで gate する（`LocalWindowInfo`）。
    アプリがバックグラウンドにある間、通知シェードが下りている間、設定ダイアログ（独立ウィンドウ）が
    開いている間はアラートを保留する — 誰も見ていないウィンドウに出しても、Snackbar が見られないまま
    タイムアウトして消費されてしまうため。フォーカスが戻った時点で提示する。
  - Snackbar のアクションは、その通知自身のネクストアクション（下表）を実行する。通知センターの行と同じ
    `notificationRowAction` を通る。`ResetCloudData` は専用の確認を経る必要があるためアクションなしで通知する。
  - 同時に複数届いた場合は最新の 1 件のみを通知する（Material 3 は同時に 1 件）。件数はバッジが伝える。
- **iOS / iPadOS では、同じアラートを一時的なトーストで知らせる。** 入口のあるサイドバーは、iPhone では最初の
  画面にしか表示されず、iPad では隠せるため、新しく発生した `WARNING`/`ERROR` を画面下部のトーストで
  約 4 秒表示し（「URL をコピーしました」のトーストと同時なら、その上に表示）、VoiceOver で 1 回読み上げる。
  Android の Snackbar と同じ共有の `presentation/home/NotificationAlerts` を使うので、繰り返し起きるアラートは
  どちらでも 1 回しか知らせない。Snackbar と同じく、見えない間（シーンがアクティブでない、設定シートが Home を
  覆っている）は待ち、表示しきってから提示済みにする（`AlertToastAnnouncement.swift`）。Snackbar と違い、表示中に
  届いた新しいアラートは表示中のものを置き換えず、その次に表示する。`NotificationAlerts.markAlertsSurfaced(shown)` は
  表示したものとそれより古いものだけを提示済みにし、新しいものは残すため。ただし、表示を待っている間や別の
  トーストの表示中に複数届いた場合は、Snackbar と同じく最新の 1 件だけを表示する。`markAlertsSurfaced(shown)` が
  それより古いものも一緒に提示済みにするためで、件数は通知センターの行が伝える。トーストは押せない。
  次の手順は文言自体と通知センターの行が担う。macOS ではトーストを出さない（行のあるサイドバーが常に表示されて
  いるため）。
- **通知センターに残るすべての通知はネクストアクションを持つ**（`AppNotificationAction`）。行をクリックすると
  そのアクションが実行され、`ResetCloudData` だけは破壊的操作のため行クリックではなく専用の
  インライン確認ボタンを持つ。クリック可能な行は、設定画面の `LinkRow` と同じ見た目
  （primary 色 + hover 時に下線）でそれを示す。

| ネクストアクション | 発生源 | 挙動 |
| --- | --- | --- |
| `OpenUrl(url)` | 新バージョン通知（アプリ内アップデート経路が無い場合——`UpdatePlan.OpenReleasePage`/`NotOffered`。[background-update.ja.md](background-update.ja.md) の「アプリ内アップデート」参照） | リリースページを外部ブラウザで開く |
| `ShowFeedDetail(feedId)` | フィード消失(410) / URL 変更(301/308)。消えたフィードも毎回更新されるため、410 の通知はまとめて 1 フィード 1 件のままにする（タイトルで判定するので、名前を変えると別の 1 件になる）。URL 変更は発生時に 1 回だけ通知する | フィード一覧で該当フィードを選択（一覧をクリックしたときと同じ）。狭い幅ではフィード一覧はペインではなくモーダルナビゲーションドロワーであり、バックグラウンドの通知でこれを不意に開くのは驚きの副作用になってしまうため、ドロワーには触れずそのフィードの記事一覧まで進む — `ui/home/HomePaneLayout.kt` の `paneForFeedDetail` を参照 |
| `ShowSettingsTab(tabId)` | 同期エラー（`SchemaVersionException` は `updates`、その他は `cloud_sync`）；最後に完了した同期から 1 日以上経って回線のために保留された同期（`NotificationText.SyncDeferredLong`。1 件にまとめた `WARNING` で、同期かクラウドデータのリセットが完了するか、保留が解除されると取り下げる。[sync-architecture.ja.md](sync-architecture.ja.md) の「ネットワークゲート」参照）（`cloud_sync`）；アプリ内アップデート経路がある場合の新バージョン通知（`updates`） | 設定ダイアログを該当タブで開く（Android ではカテゴリ一覧ではなく、該当カテゴリの画面を直接開く）。`cloud_sync` タブは `SyncRepository.lastSyncError` を失敗理由として表示し、その理由が認証失敗のとき（`SyncRepository.lastSyncAuthFailed`）は接続済みプロバイダの「同期データをリセット」に代えて**連携し直す**アクションを提示する。`updates` タブは開いた時点で自動的に更新確認を行う |
| `ShowInfoDialog(detail)` | macOS の translocated 警告 | 原因と対処法の説明ダイアログを表示（画面遷移しない） |
| `ShowInfoDialog(detail)` | フィード更新で、対象のどのフィードにも接続できなかったとき——すべてがタイムアウトしたか、応答をまったく得られなかった（`RefreshCycleRunner` から `reportRefreshOutcome` の `isUnreachable` 経由）——多くはオフライン。エラーで応答したフィード（HTTP ステータス、404/410、読めない内容）は数えない: 接続を確認しても解決せず、フィード一覧がすでに印を付けているため。同じ内容はまとめるので、失敗が続いても 1 件のまま。更新がすでに到達不能で終わった自動サイクルに手動の更新が合流したとき（`RefreshCycleRunner.joinAutomaticCycle`）は、同期中にこの通知が消されていることがあり、合流した操作も同じ失敗を結果として表示するため、通知をもう一度出す | 原因と対処法の説明ダイアログを表示（画面遷移しない） |
| `ShowInfoDialog(detail)` | トークンが平文ファイルに残ったとき（`CloudSession`）——`TokenStorage.save()` が `TokenSaveOutcome.PLAINTEXT_FILE` を返した場合。OS のセキュアな認証情報ストアに到達できなかったか、（Android で）セキュアな書き込みは成功したが古い平文のコピーを削除できなかった場合 | 原因と対処法の説明ダイアログを表示（画面遷移しない） |
| `ShowInfoDialog(detail)` | トークンをどこにも保存できなかったとき（`CloudSession`）——セキュアストアにも平文フォールバックファイルにも書き込めず `TokenSaveOutcome.NOT_PERSISTED` が返った場合。再起動後に再接続が必要 | 原因と対処法の説明ダイアログを表示（画面遷移しない） |
| `ShowInfoDialog(detail)` | UI が引き渡したローカル書き込みが失敗したとき（`LocalWriteFailureReporter`。上記「ローカル書き込みの失敗」参照）——`LocalWriteFailureKind` ごとに 1 件にまとめ、`ERROR` レベルで出す | その分類の原因と対処法の説明ダイアログを表示（画面遷移しない） |
| `ResetCloudData` | `CloudDataIncompatibleException` | 専用のインラインボタン → 確認ダイアログ → クラウドDBをタイムスタンプ付き名前で退避してから作り直す（[sync-architecture.ja.md](sync-architecture.ja.md)「クラウドデータのリセット（退避）」参照） |

`AppNotification(id, level: INFO|WARNING|ERROR, text: NotificationText, timestampMillis, action)`。
Repository は通知の `text` をデータ（`NotificationText.FeedGone(title)`、`NotificationText.SyncFailed(ErrorKind)` など）として
出力し、文字列にはしない。行を描画する UI がローカライズする（ベタ書き禁止）。`ShowInfoDialog` の `detail` も同様に
`InfoDialogText`。どちらも単純なデータクラス／enum なので、`AlertKey`（level + text + action）は構造的に比較できる。

## エラーの重大度と通知先（抜粋）

| エラー | 自動リトライ | 通知センター |
| --- | --- | --- |
| `FeedTimeoutException` / `FeedFetchException` | ✅\* | ✅\*\*\* |
| `FeedParseException` | ❌ | ✅\*\*\* |
| `CloudStorageException` | ✅\*\* | ✅ |
| `CloudStorageFullException`（クラウドストレージの空き容量不足） | ✅\*\*（空きができるまで失敗し続ける。その間も、未送信の変更は outbox に残り失われない） | ✅ |
| `SyncConflictException` | ✅（内部） | ❌ |
| `CloudAuthException` / `SchemaVersionException` | ❌ | ✅ |
| `CloudDataIncompatibleException`（破損/非互換なクラウドDB／制約違反データ） | ❌（リセットまたは手動同期の成功まで**自動**同期そのものが抑制される — `SyncTrigger.AUTOMATIC` ゲート。[sync-architecture.ja.md](sync-architecture.ja.md)「自動同期の抑制」参照） | ✅ |
| `FeedNotFoundException(isGone=true)` | ❌ | ✅ |
| ローカル書き込みの失敗（フィード一覧・既読/スター・グローバル設定。「ローカル書き込みの失敗」参照） | ❌（画面を元に戻すので、ユーザーがもう一度操作する） | ✅（分類ごとにまとめて 1 件） |
| `UpdateException`（チェック/ダウンロード/検証/インストールの失敗） | ❌（ユーザーが Updates 設定タブの「再試行」、またはトレイ／Help メニューのアップデート項目（Updates タブを開く）を押した時のみ再試行） | ❌（代わりに Updates タブ（とトレイ／Help メニュー項目のラベル）で提示する——[background-update.ja.md](background-update.ja.md) の「アプリ内アップデート」参照。通知センターに届くのは「更新があります」/「インストール準備完了」という情報通知のみで、上記の `ShowSettingsTab`/`OpenUrl` 経由） |

\* `FeedFetcher` が自動リトライするのは実際のタイムアウト時のみで、`FEED_TIMEOUT_RETRY_COUNT` 回まで追加試行する。
タイムアウト以外の `FeedFetchException`（5xx ステータス等）は同一フェッチ内では再試行しない。

\*\* `sync()` 1回の中で `repeat(SYNC_MAX_RETRY)` が再ループするのは `SyncConflictException` のみで、それ以外の
エラー（`CloudStorageException` を含む）は即座に return する。ここでの「自動リトライ」はループ内の再試行では
なく、次回のスケジュール済み同期試行を指す。例外は流量制限と、読み取りの一時的な失敗（接続の途切れ、タイムアウト、
5xx）で、これらはストレージ層が操作の中で待ってやり直す（「層ごとの処理」参照）。それでも駄目だった場合に限り
`CloudStorageException` になる。

\*\*\* 失敗したフィードごとに 1 件ずつ入るわけではない（失敗中のフィードはフィード一覧で示す）。通知センターに入るのは、
1 回の更新で対象のどのフィードにも接続できなかったときの `NotificationText.RefreshFailed` の警告 1 件だけで（上記の
「次のアクション」の表を参照）、同じ内容はまとめられる。いずれかのフィードが応答した更新（成功でもエラーでも）では
何も追加しない。

## 定数（`core/Constants.kt`、抜粋）

`SYNC_MAX_RETRY=3`, `FEED_TIMEOUT_RETRY_COUNT=1`, `SYNC_DEBOUNCE_MS=5000`,
`CONNECTION_TIMEOUT_MS=10000`, `READ_TIMEOUT_SECONDS_DEFAULT=30`, `MAX_REDIRECTS=5`,
`UPDATE_DOWNLOAD_SOCKET_TIMEOUT_MS=60000`。このファイルには他にも定数がある（例:
`SQLITE_BUSY_TIMEOUT_MS`, `REQUEST_TIMEOUT_MS`, `MAX_SYNC_DB_SIZE_BYTES`, `TOKEN_EXPIRY_SKEW_MS`,
`OAUTH_CONNECT_TIMEOUT_MS`）— ここに挙げるのはエラー処理・リトライに最も関係するものに限る。
