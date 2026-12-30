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

特に記さない限り、失敗を伝播させると Android と Apple ではアプリが終了する。典型的な原因は、別の書き込みのロックの背後で
読み込みが `busy_timeout` を待ち切ることである。

- フィード更新の最後に行う favicon の書き込み（`FeedRepository.applyFavicon`）。失敗すると、そのフィードは
  favicon がないままで、「favicon が見つからなかった」という記録も付かない。次の更新でもう一度探して
  保存する。例外を伝播させると、取得済みでまだ反映していないフィードを含めて、更新全体がキャンセルされる。
- 起動時の保守処理と定期更新ループの各ステップ（`runMaintenanceStep`: 更新サイクルの各段階、キャッシュの削除、更新の確認、索引の再構築）。
  失敗してもそのステップだけが終わり、次の実行がやり直す。伝播させると、後のステップが飛ばされるか、ループがそのセッションの間
  止まる。
- 失敗した既読・スターの書き込みの後の、記事の読み直し（`HomeViewModel.revertFailedArticleWrite`。下の「ローカル書き込みの失敗」）。
  書き込みの失敗はすでに報告してある。ここで失敗すると、その書き込みが置いた固定表示を外し、残りは `articles` の次の変化で
  合わせる。伝播させると、表示のためだけにアプリが終了する。
- FTS の検索クエリ（`ArticleRepository.search`）。インデックスが失敗したときは、エラーではなく検索結果なしを返す。
- クラウド同期設定タブの「最終同期時刻」の読み取り（`CloudSyncController`）。UI の状態にしか使わない。
- 連携の解除や切り替えの前の確認で示す、本文がこの端末にない記事の件数の読み取り（`CloudSyncController.countMissingTexts`）。失敗したときは
  件数なしで確認する。例外を伝播させると、ユーザーがプロバイダーとの連携を解除できなくなる。
- 購読直後の検索インデックスへの追いつき（`FeedRepository.subscribeFeedTracked` の `indexMissing()`）。
  フィードと記事はすでに保存済みで、次の `indexMissing()` が索引に入れる。失敗を伝播させると、成功した
  購読が呼び出し元にはエラーとして見えてしまう。
- Apple SDK の検索インデックスの準備（`KeryxSdk.start` の `createTable()` と `prepareSearchIndex()`）。
  失敗しても、次の起動か更新がテーブルを作り直して補完するまで、検索に欠ける行が出るだけである。
  `start` から伝播させると、アプリ全体が開かなくなってしまう。
- デスクトップが起動時に行う、検索索引に欠けている記事の索引付け（`backfillSearchIndex`）。失敗しても、次の更新・同期・起動が索引に
  入れる。ウィンドウを開く前に行って伝播させると、アプリ全体が開けなくなる。
- Android のバックグラウンド更新の前に行う検索インデックスの準備（`FeedRefreshWorker` の
  `createSearchTableIfAbsent()` と、そこから始める補完）。失敗しても、上と同じく次の実行か起動がテーブルを作る。伝播させると
  サイクル全体が再試行になり、テーブルを必要としない更新と同期まで飛ばしてしまう。
- Apple アプリが起動前に行う `local_settings.json` の読み込み（`KeryxSdk.savedLocalSettings`。テーマと
  「最小化して起動」に使う）。失敗したときは、この起動では既定値を使い、同じファイルを読む `start` が起動失敗の
  画面で失敗を伝える。伝播させると、その画面より前にアプリが終了してしまう。`start` の外で、Swift が捕捉できない
  呼び出しとして動くためである。
- 選択した記事の本文の読み込み（`HomeViewModel.applyHydratedSelection`）。失敗したときは、選択した記事の見出しを本文なしで
  表示する（`ReaderContent.Header`）。記事一覧・ツールバー・リーダーはすべてその記事のままで、選び直せば再試行する。
  デスクトップでは、伝播させると新しい選択の下に前の記事がリーダーに残ってしまう。
- リーダーのページャーによる、ページの本文の読み込み（`ArticleContentCache.request`。表示中のページの前後のページ）。
  失敗したときはそのページは本文なしのままで、そのページへの次の要求（ページの再表示や選択の移動）が再試行する。
- 起動時の、前回選択していた記事の復元（`readHomeLaunch`）。失敗したときは、何も保存されていなかった
  ものとして記事を復元しない。本文の読み込みに失敗した選択も次の起動のために保存されるので、毎回失敗する読み込み
  （Android の `CursorWindow` に収まらない大きな行など）だと、伝播させれば起動が毎回
  失敗し、Home が開かなくなってしまう。
- この ViewModel が削除したのに一覧にまだ表示されている項目の、生存チェック（`DeletedItemFallback`。
  `HomeViewModel` が `getFeedById` / `getTagById` / `getFolderById` で配線する）。失敗したときは「生きていない」とみなし、
  選択のフォールバックを保留したままにして、次に届く一覧の値で決める。一覧に表示されなくなった項目を消えたとみなす前に行う
  `HomeViewModel.catchUpIdRemapFromDb` の読み直しが失敗した場合も同じである。その不在は読み直しのきっかけになった一覧の値で
  判断し、より新しい値では判断しない（新しい値には改めて読み直しを行う）。[app-architecture.ja.md](app-architecture.ja.md) の
  「id の振り直し」を参照。
- マージが行ったタグ/フォルダー/フィード id の振り直しを公開するための `ks_id_remap` の読み取り（`IdRemaps.publishFromDb`。
  同期マージのコミット後と、リフレッシュのリダイレクトによるマージのあと）と、起動時にバックグラウンドで行う初回の読み込み。
  結果を使うのはデータベースの外で保持される id だけで、書き込みはどれも古い id を自分で解決する。伝播させると、コミット済みの
  マージが失敗した同期になる。初回の読み込みが失敗しても、マップは空のまま `loaded` の gate は開く。選択を復元する前に
  `prepareHomeLaunch` がもう一度読み、それも失敗したときに限り、移動済みの id で保存されていたタグ/フォルダーの選択は、
  項目が消えた場合と同じく「すべてのフィード」へ戻る
  （フィードの選択はデータベースから解決するので影響を受けない）。この戻りは選択として保存されるため、その後の公開や
  起動でも元の選択には戻らない。
  [app-architecture.ja.md](app-architecture.ja.md) の「id の振り直し」を参照。
- `local_settings.json` の保存（`SettingsRepository.saveLoggingFailure`。`saveLocalSettings` / `mutateLocalSettings`
  の裏で動くバックグラウンドの書き込み側と、id の振り直しの書き換え）。UI と `getLocalSettings` が読むメモリ上の値はすでに
  更新済みで、次の保存が最新の値をもう一度書くので、失敗はログに残して書き込み側は続行する——例外を外へ出すと書き込みの
  ループが終わり、以後どの保存もディスクに届かなくなる。`SettingsRepository.completeSetup`（セットアップ完了）と
  `flush`（終了時）はベストエフォートではなく、失敗は呼び出し元に届く。
- 長い保留の警告のための「最終同期」の読み取り（`SyncRepository.warnIfDeferredLong` の `lastSyncedAt()`）。保留を
  記録している間、保留のロックの内側で実行され、`NotificationText.SyncDeferredLong` を出すかどうかを決めるだけである。
  失敗はログに残して警告を出さずに続行し、次の保留で再判定される。例外を伝播させると、保留の記録と、同期を再開する
  待機ジョブの起動を壊してしまう。
- 離れた後の受信のローカルな処理（`DeltaSync.receiveTrailingFrom` の取得と畳み込み。`trailingLocalStep` を通す）。
  この端末が離れた世代のファイルをダウンロード・検証・畳み込みする途中のローカルな失敗——DB アクセスではないが、同じ判断——は
  ログに残して一時的な失敗として扱い、そこから先は何もマージも記録もせず、次の同期がもう一度試す
  （クラウドストレージが渡さないファイルはローカルの失敗ではなく、そのファイルだけを次の同期に回す）。畳み込み全体のマージが
  使えないデータを見つけた後に 1 ファイルずつマージする途中（`mergeTrailingFetched`）で失敗した場合は、それまでに単独で
  マージしたファイルとその記録はコミットされたまま残る。その世代はもう現在の世代ではなく、例外を出すと、ローカルの
  不具合が続く間、どの同期でも現在の世代の送信が止まってしまう。最後に一時ファイル（展開したダウンロードと畳み込み
  ファイル）を消すのもベストエフォートである: 消せないファイルはログに残して置いておき、受信がマージ・記録したものを
  取り消すことも、同期を失敗させることもない——次の畳み込みファイルの作成はそのパスにあるものを先に消し、次の展開は
  ダウンロード先のファイルを上書きする。その隣に残った `-journal` は上書きされないが、新しいファイルには及ばない: ダウンロード
  したファイルはまず読み取り専用で開かれ、SQLite はジャーナルを書き戻さずにそれを拒むので、そのファイルは一時的な失敗
  となり、その失敗がファイルとジャーナルを消そうとする（ファイルとジャーナルはそれぞれ単独で消そうとし、失敗はスロー
  せずにログに残す）。その削除まで失敗しても、同じファイルの次の試行が同じように一時的に失敗してもう一度消そうとする——
  ジャーナルが新しいファイルに及ぶことはやはりない。記録の読み書きはこの対象ではなく、従来どおり伝播して同期を失敗させる。マージも `trailingLocalStep` を通らないが、その失敗はマージの `Result`
  （`mergeAndRefresh`）として返り、離れた後の受信が同期を失敗させずに処理する——使えないデータなら、単独で使えないと
  示されたファイルだけをマージせずに既読として記録し（複数ファイルの畳み込みは 1 ファイルずつマージし直す）、それ以外は
  一時的な失敗としてログに残して次の同期がもう一度試す。
- 同期のそれ以外の一時ファイルを消す処理（`DeltaSync`）。同期の試行の終わりに消す、展開したダウンロードと、
  送信・畳み込み・本文のアップロードが作っていたファイル（`syncAttempt`）。離れる前の受信の終わりに消す、展開したダウンロードと、受信が終わったときに消す畳み込みファイル
  （`receiveBeforeLeaving`）。受信が終わらなかったときの受信の畳み込みファイル（`ks-receive.db`、`receive`）。ダウンロードの途中のファイル
  （`<name>.part`。ダウンロードが失敗した時点でも消す、`downloadAndValidateUnchecked`）と、有効でなかった展開ファイル
  （`downloadAndValidate`。もう一度ダウンロードする前にも消す、`validCached`、`downloadAndValidateUnchecked`）、キャンセルされたデルタの一括ダウンロードが
  残したダウンロード（`fetchDeltas`）。ダウンロードした、または書き込んだポインタのローカルのコピー（`downloadPointer`、`withPointerFile`）と、壊れた本文ファイルの印の手元のコピー（`markUnusable`）。再開する送信の保存ファイルを確かめるための展開コピー（`pendingFileMatches`）。送信の書き出した
  ファイル（行がなく、アップロードせずにコミットするものも含む）と、書き込めなかった保存ファイル（`sendDeltas`、`recordAndUpload`）。最初のベースのスナップショット・区分・
  目録（`sendFirstBase`）。ダウンロードした、または作っている本文ファイル（`BodyFetcher`、`BodyUploader`）。畳み込みの
  ファイル（`buildBase`）。DB アクセスではないが、同じ判断である:
  消せないファイルはログに残して置いておき、スローしない。後片付けからスローすると、すでに伝わっている、または返されようとしている失敗——たとえば
  ダウンロードがたどり着いたコピーを記録する DB の失敗で、それ自体として呼び出し元に届かなければならない——を置き換えるか、
  完了した同期を失敗させてしまう。残ったファイルに害はない: ダウンロードと畳み込みファイルは、上の離れた後の受信のものと
  同じ理由による。`.part` は、同じ名前の次のダウンロードが上書きし、次の試行のダウンロードキャッシュの整理が消す
  （`.part` で終わる名前は一覧に載らない）。ポインタや確かめた送信のローカルのコピーは、次に読まれる前に上書きされる。
  書き出したファイル、スナップショット、区分、作っている本文ファイル、畳み込みファイルは、同じパスへの次の作成が先に消し、消せなければその作成が
  失敗するので、残ったファイルの上に何かが作られることはない（畳み込みの圧縮したコピーは、次の畳み込みのものが上書きする）。どの送信も記録して
  いない保存ファイルはアップロードされることがなく、同じ番号の次の送信が上書きするか、次の同期の保存ファイルの掃除が
  消す。
- 送信の後の記事の本文の取得（`BodyFetcher.fetchWanted`）。DB アクセスではないが、同じ判断である: ダウンロードできない、または使えない
  本文ファイルはログに残し、その記事は本文を待ったままにする。ダウンロードできなかったものは次の同期がもう一度試す。中身が使えないものは、ファイルか
  ビルドが変わらない限り、最長 1 日は試さない（`ks_unusable_body_files`）。そのために同期を失敗させると、すべての行が届いた同期を失敗と
  報告することになる。本文の保存は通常の DB アクセスで、失敗すれば同期も失敗する。使えないファイルの
  記録（`ks_unusable_body_files`）はそうではない: ダウンロードを省くためだけのものなので、読み書きに失敗しても、次の同期がファイルをもう一度
  ダウンロードするだけで済む。伝播させると、ほかの本文を取得できず、同期も失敗する。
- 選択中の記事が本文を待っている間の、変更のたびの行の読み直し（`HomeViewModel.obtainMissingBody`）。失敗すると
  `BodyProblem.LOCAL_FAULT` を示し、記事が選択されている間、行を読み直す（最初は 1 秒待ち、倍にしながら最大 30 秒。ほかの文章が保存されればすぐ）。伝播させるとアプリが
  終了し、あきらめると後の同期が届けた文章が表示されない。
- 開いた記事の本文を取得した後の索引付け（`DeltaSync.indexOpenedBody`。求めたリーダーがどうなっても、保存のコミットが始める）。文章は保存して表示しており、次の
  `indexMissing()` が検索できるようにする。

開いた記事の本文の取得（`SyncRepository.fetchBody`）は利用者が求めたものなので、失敗は表示する: リーダーは文章の代わりに原因と次にすることを
示し（`BodyProblem`: `NOT_CONNECTED`・`SIGN_IN_NEEDED`・`UNREACHABLE`・`NOT_FOUND`・`LOCAL_FAULT`・`NEWER_VERSION`）、記事を選び直すとやり直す。
接続・切断・切り替えと、その接続で最初に受信を終えたとき（文章のありかが分かることがある）にもやり直す: それより前に見つけた原因は、
その後のことを何も言わないためである。`LOCAL_FAULT` は、この端末が文章を保存できなかった原因すべてを指す——ディスクが一杯だった、マージが書き込みロックを `busy_timeout` より長く持っていたなどで
DB アクセスが失敗した——。これは例外にせずログに残す: 記事の見出しは表示しており、文章は次の同期でも保存されるため。通知は出さない。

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

## 起動時の失敗

データベースを開けなかった（マイグレーションできなかった）場合や、Home が復元する内容を読めなかった場合。通知を出す UI が
まだ無いので、専用の画面（Compose の `ui/startup/StartupGate`、SwiftUI の `StartupErrorView`）がアプリの代わりに表示され、理由と対処を伝える。種類は
`presentation/startup/startupFailureKind` が例外の型か SQLite の結果コードから決める: `DATABASE_TOO_NEW`（アプリを更新する。
再試行しても直らないので再試行は出さない）、`DISK_FULL`（空き容量を増やしてから再試行する）、`OTHER`（再試行し、だめなら端末を
再起動する）。失敗したマイグレーションは巻き戻されているので、再試行は同じファイルからやり直す。デスクトップは、新しすぎる
データベースを最初のウィンドウより前にメッセージボックスで知らせ、それ以外の起動の失敗は例外として扱う。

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

主なサブクラス:

- 先頭に `message: String` を取るもの: `FeedFetchException(statusCode, noResponse)`、`FeedParseException`、
  `FeedNotFoundException(isGone)`、`CloudAuthException`、`CloudStorageException`（サブクラス
  `CloudStorageFullException`: 空き容量不足、`CloudDownloadTooLargeException`: 端末がダウンロードする上限より大きいクラウドのファイル、`SendTooLargeException`（`domain/DeltaSync.kt`）: 端末が受け付けるより大きい送信ファイル、`CloudDownloadNotSavedException`: この端末で書き込み、展開、検査ができなかったダウンロード。後の 3 つの表示はほかのストレージのエラーと同じ）、`CloudDataIncompatibleException`。
- `message` を取らず固定のテキストを持つもの: `FeedDiscoveryException(candidates)`、`FeedTimeoutException`、
  `SyncConflictException`、`SchemaVersionException(localVersion, cloudVersion)`。
- `message` が後に来るもの: `UpdateException(stage, message)`、`NextcloudServerException(problem, message)`（サインイン前に
  拒否されたサーバーのアドレス。`NextcloudServerProblem` ごとに専用の `ErrorKind`——`NEXTCLOUD_HTTPS_REQUIRED`・
  `NEXTCLOUD_NOT_FOUND`・`NEXTCLOUD_UNREACHABLE`——があり、サーバーのダイアログに表示する）。

「不正なフィード URL」専用の例外は存在しない——購読処理は URL の構文を検証してからフェッチするわけでは
ないため、不正または非対応の URL は他のフェッチエラーと同様、フェッチ自体が失敗した際に
`FeedFetchException` として表面化する。

補助拡張: `isOk` / `isErr` / `valueOrNull` / `valueOrElse`（早期 return 付きの取り出し）/ `errorOrNull` / `fold` / `onOk` / `onErr` / `map`。

## 層ごとの処理

- **DataSource 層**: Ktor / SQLite の例外を `KeryxException` サブクラスへ変換する。上位に生の例外を漏らさない。
  - `FeedFetcher`: 304 / 301・308（恒久リダイレクト、URL 更新）/ 302・303・307（一時）/ 410 / 404 /
    4xx / タイムアウト（定数回リトライ）を判別。HTML ページなら `FeedDiscovery` で候補を探し
    `FeedDiscoveryException` を返す。最大 5 回のリダイレクトループガードあり。
  - `DropboxStorage`: 401/403 → `CloudAuthException`、409 `path/conflict`（upload）→ `SyncConflictException`、
    409 `path/not_found`（get_metadata）→ 存在しない、を判別。Dropbox はアップロードのエラーをすべて 409 で返すので、
    競合とするのは `path/conflict` のタグ（そのパスにファイルがある、またはリビジョンを確かめる `strict_conflict` の
    書き込みで別のリビジョンがあるかファイルがない）だけである。`path/insufficient_space` は
    `CloudStorageFullException`（下記）、それ以外の 409（`path/too_many_write_operations`、`path/disallowed_name`、
    `payload_too_large` など）は何も書いておらず、ただの `CloudStorageException` とする。
  - `NextcloudStorage`: 412（古い `If-Match`、または `Overwrite: F` の `MOVE` の移動先がすでにある）→
    `SyncConflictException`。423（Locked: 別の書き込みがファイルか `/Keryx` をロックしている）は何も書いておらず、ただの
    `CloudStorageException` とする。同期は失敗し、次の同期がやり直す。書き込みなので、操作の中ではやり直さない。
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
    **読み取り**（`download`、`downloadListed`、`metadata`、`metadataListed`、`list`、`serverNow`、`authenticate`、そして何も作らない Google Drive の `reserveCreate`）を、1 秒、2 秒（それぞれ最大 0.5 秒の
    ジッター付き）待ってからやり直す。回数は最大 `CLOUD_TRANSIENT_MAX_RETRIES`（2）回で、しかも、失敗した試行とその
    あとの待ち時間の合計が `CLOUD_TRANSIENT_RETRY_BUDGET_MS`（10 秒。接続タイムアウトと同じ）に収まる間だけ。やり直しが
    役に立つのはすぐに起きる失敗だけなので、10 秒の接続タイムアウトや 60 秒のリクエストタイムアウトに達した試行はやり直さない。
    始まったやり直しは通常のタイムアウトに従う（やり直した大きなダウンロードが完了できるように）ので、失敗する読み取りが
    報告されて同期の mutex を手放すまで、1 回の試行より約 10 秒長くかかることがある。流量制限の待ち時間はこの上限に数えない。
    **書き込み**はこの方法ではやり直さない。タイムアウトや 5xx になった書き込みは、サーバーですでに実行されているかもしれず、
    やり直すと自分の書き込みを別の端末の書き込みと取り違えるおそれがある（rev 付きのポインター書き込みなら、自分の新しい rev を
    見てしまう）。書き込みのやり直しは次の同期に任せる。読み取りが諦めたとき、および書き込みでは、失敗は素の
    `CloudStorageException` になる（印の `CloudTransientException` は `data/cloud` の外に出ない）。流量制限のやり直しとは
    回数を別に数える。
  - **保存できないダウンロード（全プロバイダー共通）**（`data/cloud/CloudFileTransfer.kt`）: 保存先のファイルを開く、または書き込むときの失敗
    （ディスクが一杯など）は、接続の切断と同じ `IOException` だが、書き込む箇所で `CloudDownloadNotSavedException` にし、操作の中で再試行しない。
    `CloudStorageException` の一種で、専用の `ErrorKind` はない。ダウンロードした後にこの端末が展開や検査に失敗したときも同じである。区別するのは 2 か所で、
    開いた記事の本文（`BodyProblem.LOCAL_FAULT`）と、ダウンロードの失敗の回数（健全なファイルを「取得できない」とみなさないため。`FailedDownloads`）である。
  - **転送にかけてよい時間（全プロバイダー共通）**（`data/cloud/CloudFileTransfer.kt`）: 60 秒のリクエストタイムアウトは、
    同期データのファイル（差分、ベース、差分同期以前のデータベース）の中身を運ぶリクエストを除く、すべてのリクエストに
    適用する。これらのファイルは数百 MB になりうるので、データが動いている限り `CLOUD_TRANSFER_TIMEOUT_MS`（1 時間）まで
    かけてよい。まったく動かなければ、ダウンロードは `CLOUD_TRANSFER_STALL_TIMEOUT_MS`（60 秒）、アップロードは
    `CLOUD_UPLOAD_STALL_TIMEOUT_MS`（5 分）で打ち切る: 接続が受け取ったバイトは、遅い上り回線ではバッファに数分とどまりうる
    ためである。ダウンロードの停滞はエンジンの
    ソケットタイムアウトで（`fileDownloadTimeout`）、アップロードの停滞は接続が受け取ったバイトで（`uploadFile`）見張る。
    CIO は何も*読めない*ソケットを無通信とみなすので、動いているアップロードまで打ち切ってしまうためである。ポインタと
    マーカー（`.json`）は 60 秒のまま: ポインタの書き込みは早く終わらなければならない（`KS_ORPHAN_SETTLE_MS`）。
  - **クラウドストレージの容量不足（全プロバイダー共通）** → `CloudStorageFullException`（`ErrorKind.CLOUD_STORAGE_FULL`。
    文言は、空きを作ることと、リセットで不要になったデータも減らせることを案内する）: reason が `storageQuotaExceeded` の Google Drive の 403（そのままでは認証エラーと
    して扱われてしまう）、Dropbox の 409 `path/insufficient_space`、OneDrive（`quotaLimitReached`）と Nextcloud の
    507。Dropbox は書き込みのガードに負けたときも同じ 409 を返し、エラーのタグ（`path/conflict`）で区別する:
    容量不足を `SyncConflictException` にしてはならない。そうすると、ポインタの書き込みはほかの端末に負けたと受け取り、
    送信は無駄にファイルを検索することになる。待っても空きは増えないので、操作の中ではやり直さない。
  - `DatabaseMerger.merge` はマージ失敗を SQLite の**エラーコード**（`SQLiteException.resultCode`。
    メッセージ文字列ではない）から分類する。`CloudDataIncompatibleException` にするのは、クラウドが原因だと確かめられた
    場合に限る——ダウンロードしたファイルの破損、クラウドの行による制約違反（ローカル DB を原因から除外できたとき）や
    ダウンロードしたファイルの移行中の制約違反、外部・レガシースキーマ——ので、ローカルの孤児行がクラウド由来の違反を
    隠すことはない。それ以外（一時的な失敗、アプリのバグ、破損したローカル DB、ローカル DB に元からあった外部キー違反、
    確定できなかったもの）はそのまま再送出する。[sync-architecture.ja.md](sync-architecture.ja.md) の「マージ失敗の分類」を参照。
  - **OAuth トークンのリフレッシュと資格情報の供給**（`data/cloud/OAuthTokens.kt`、`domain/CloudSession.kt`）。
    リフレッシュやプラットフォームトークンの取得は、接続の途切れ・タイムアウト・トークンエンドポイントからの
    408 / 429 / 5xx・利用可能なトークンにデコードできない応答などで一過性に失敗することも、資格情報そのものが拒否された
    （`invalid_grant`、`invalid_client`、401 / 403）ことで失敗することもある。前者は `CloudStorageException` となり、
    次の同期がやり直す。後者だけが `CloudAuthException` となり、ユーザーに再接続を促す。
  - **トークンストアの読み出し**（`data/cloud/TokenStorage.kt`、`domain/CloudSession.kt`）。
    読み出し失敗（Keychain がロックされている、Keystore に一時的に到達できない、ファイル I/O エラーなど）は「未接続」とは
    区別する。これは `CloudStorageException` として報告され、プロバイダーは接続済みのまま次の同期がやり直せるようにする。
    ストアが実際に空か、恒久的に読めない資格情報しか持たない場合だけが null を返し、未接続として扱う。一部のバックエンドは
    項目の不在と読み出し失敗を区別できない（例：Windows 版 java-keyring は両方とも同じ `PasswordAccessException` を投げ、
    Android 12 より前の Keystore はサービスに到達できないことを鍵の不在として報告する。
    [known-issues.ja.md](known-issues.ja.md#android-11-以前-keystore-に到達できないと未接続と読まれることがある) 参照）。
    そのようなプラットフォームでは、一時的な失敗が未接続として報告されることがある。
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
- **記事 URL のコピーの確認。** どの経路からコピーしても、コピーした記事がリーダーに表示中の記事であれば、リーダーの
  コピーボタンに ✓ を表示する。コピーにアプリ自身の確認も要るかどうかは、両 UI とも共有の `articleUrlCopyPlan`
  （`confirmInApp`）が決め、リーダーではなく各 UI の 1 つのコピー処理が実行するので、どの経路のコピーにも適用される——
  リーダーが画面に無いときや、別の行をコピーしたときも含む（[external-spec.ja.md](external-spec.ja.md#複数の経路から実行できる操作) 参照）。
  プラットフォームごとには次のとおり:
  - **デスクトップ（Compose アプリ）:** ✓ が確認で、それ以外は何も出さない。コンテキストメニューは開くときに行を選択するので、
    コピーした記事はリーダーに表示中の記事である。
  - **Android:** API 33 未満では、どのコピーでも M3 の `Snackbar`（「URL をコピーしました」）も表示する。コピー 1 回につき 1 つで、
    表示時間は M3 の標準（Short）。上記の「スナックバーが無い」に対するプラットフォーム固有の例外の一つである（もう一つは後述の `ForegroundAlertSnackbar`）。API 33 以降は
    OS 側がクリップボードコピーの確認を表示するため、Snackbar を出すとそれと重複してしまう（`platform/PlatformOs.kt` の
    `platformShowsOwnCopyConfirmation`）。
  - **iOS（SwiftUI アプリ）:** iOS はクリップボードコピーの確認を OS 側で表示せず、リーダーの ✓ も画面に無いことが多い
    （長押しした行は選択されず、iPhone 幅ではリーダーが表示されない）ため、どのコピーでも画面下部に一時的なトースト
    （「URL をコピーしました」）を約 2 秒表示し（下端に新着ピルが出ているときはその上に出す）、VoiceOver で 1 回読み上げる。
  - **macOS（SwiftUI アプリ）:** デスクトップの規約どおり、トーストは出さず ✓ で確認する。リーダーが表示していない記事の
    コピー（キーボードや VoiceOver から開いたコンテキストメニューは行を選択しない）は、代わりに VoiceOver で読み上げる。
- 履歴はセッション中のみ保持（DB 保存なし）。記録するのは「後から見返す価値がある内容」に限る:
  エラー・警告に加え、`INFO` は新バージョンの通知のみ。**新着記事は通知センターには記録しない**
  （`NewArticleNotifier` は OS 通知（トレイ）にのみ流す）——記事一覧と未読バッジで既に把握できるため。この OS 通知が
  出る条件（手動の更新では常に。すでに走っていた自動の更新に `RefreshCycleRunner.joinAutomaticCycle` で相乗りした場合も含む。
  自動の更新ではアプリが前面にない間だけ。`domain/AppForeground`）は [external-spec.ja.md](external-spec.ja.md) §9 の
  「更新のフィードバック」を参照。いずれの場合も共有ゲート `NewArticleNotifier.notifyIfEnabled`（新着件数 > 0 かつ
  `notificationEnabled` 設定）を経由する。
- **入口は、フィード一覧の下端の行で、常に表示する**（`ui/home/NotificationCenterRow.kt`、`NotificationCenterRow.swift`）。
  そのため上のフィード一覧の高さは変わらず、ほとんど空の履歴のためにツールバーの枠も使わない。件数（0 件なら出さず、開くと
  「通知はありません」）はドロワーボタンのバッジと同じ赤いピルで表示し、フィード行の素の数字にはしない。ベルは最も重い通知の色
  （`notificationBellTone`）にし、アラートのレベルも読み上げるので、重大度を色だけで伝えない。行を押すと上に一覧を開く
  （Android ではボトムシート、iPhone の狭い幅ではシート）。Compose の狭い幅ではドロワーボタンに件数を出す。記事一覧と
  `ArticleDetailPane` には入口を置かない。正確な規則は `ui-guidelines` スキルを参照。
- バックグラウンド更新中の警告は UI コンテキストが無いため通知センターにのみ記録し、**OS 通知には出さない**（OS 通知は
  新着記事専用）。下端の行（またはドロワーボタンのバッジ）はそれを既に見ているユーザーにしか届かないので、Android では
  `ForegroundAlertSnackbar`（`ui/home/HomeScreen.kt`）が `WARNING`/`ERROR`（`INFO` は除く）を発生時点で Snackbar でも通知する:
  - 各 `AlertKey`（レベル + テキスト + アクション。`core/AppNotification.kt`）につき 1 回だけ通知する——通知 id は
    `NotificationCenter.addCoalescing` が再発のたびに振り直すので使わない。また、ウィンドウが OS フォーカスを持つ間だけ
    通知する（`LocalWindowInfo`）ので、バックグラウンド・通知シェードの下・設定ウィンドウの背後で発生したアラートは、
    見られないままタイムアウトせずに待つ。
  - アクションはその通知自身のネクストアクション（行と同じ `notificationRowAction`。`ResetCloudData` は専用の確認を経る必要が
    あるのでアクションなし）。同時に複数届いたら最新の 1 件だけを通知し、件数はバッジが伝える。
- **iOS / iPadOS では、同じアラートを一時的なトーストで知らせる**（画面下部に約 4 秒、「URL をコピーしました」のトーストの上。
  VoiceOver で 1 回読み上げる）。行のあるサイドバーが画面外にあることがあるため。Snackbar と共有の
  `presentation/home/NotificationAlerts` を使うので繰り返すアラートは 1 回しか知らせず、Snackbar と同じく見えない間
  （シーンがアクティブでない、設定シートが Home を覆っている）は待ち、表示しきってから提示済みにする
  （`AlertToastAnnouncement.swift`）。Snackbar と違い、表示中に届いた新しいアラートは置き換えずに次に表示する。トーストが
  取りかかる前に複数届いた場合は最新の 1 件だけを表示する（`markAlertsSurfaced(shown)` は表示したものとそれより古いものを
  提示済みにする）。トーストは押せない。macOS ではトーストを出さない（行のあるサイドバーが常に表示されているため）。
- **通知センターに残るすべての通知はネクストアクションを持つ**（`AppNotificationAction`）。行をクリックすると
  そのアクションが実行され、`ResetCloudData` だけは破壊的操作のため行クリックではなく専用の
  インライン確認ボタンを持つ。クリック可能な行は、設定画面の `LinkRow` と同じ見た目
  （primary 色 + hover 時に下線）でそれを示す。

| ネクストアクション | 発生源 | 挙動 |
| --- | --- | --- |
| `OpenUrl(url)` | 新バージョン通知（アプリ内アップデート経路が無い場合——`UpdatePlan.OpenReleasePage`/`NotOffered`。[background-update.ja.md](background-update.ja.md) の「アプリ内アップデート」参照） | リリースページを外部ブラウザで開く |
| `ShowFeedDetail(feedId)` | フィード消失(410) / URL 変更(301/308)。消えたフィードも毎回更新されるため、410 の通知はまとめて 1 フィード 1 件のままにする（タイトルで判定するので、名前を変えると別の 1 件になる）。URL 変更は発生時に 1 回だけ通知する | フィード一覧で該当フィードを選択（一覧をクリックしたときと同じ）。狭い幅では、バックグラウンドの通知がドロワーを不意に開いてはならないので、ドロワーを開かずにそのフィードの記事一覧まで進む（`ui/home/HomePaneLayout.kt` の `paneForFeedDetail`） |
| `ShowSettingsTab(tabId)` | 同期エラー（`SchemaVersionException` は `updates`、その他は `cloud_sync`）；最後に完了した同期から 1 日以上経って回線のために保留された同期（`NotificationText.SyncDeferredLong`。1 件にまとめた `WARNING`。取り下げる条件は [sync-architecture.ja.md](sync-architecture.ja.md) の「ネットワークゲート」参照）（`cloud_sync`）；アプリ内アップデート経路がある場合の新バージョン通知（`updates`） | 設定ダイアログを該当タブで開く（Android ではカテゴリ一覧ではなく、該当カテゴリの画面を直接開く）。`cloud_sync` タブは `SyncRepository.lastSyncError` を失敗理由として表示し、その理由が認証失敗のとき（`SyncRepository.lastSyncAuthFailed`）は接続済みプロバイダの「同期データをリセット」に代えて**連携し直す**アクションを提示する。`updates` タブは開いた時点で自動的に更新確認を行う |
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
| `SendTooLargeException` / `CloudDownloadTooLargeException`（端末が受け付けるより大きい同期ファイル） | ❌（同じように失敗するため。通常の同期は引き続き試みる） | ✅ |
| `CloudStorageFullException`（クラウドストレージの空き容量不足） | ✅\*\*（空きができるまで失敗し続ける。その間も、未送信の変更は outbox に残り失われない） | ✅ |
| `SyncConflictException` | ✅（同期の中で最大 `SYNC_MAX_RETRY` 回。それでも競合していれば後の同期で\*\*） | ❌ |
| `CloudAuthException` / `SchemaVersionException` | ❌ | ✅ |
| `CloudDataIncompatibleException`（破損/非互換なクラウドDB／制約違反データ） | ❌（リセットまたは手動同期の成功まで**自動**同期そのものが抑制される — `SyncTrigger.AUTOMATIC` ゲート。[sync-architecture.ja.md](sync-architecture.ja.md)「自動同期の抑制」参照） | ✅ |
| `FeedNotFoundException(isGone=true)` | ❌ | ✅ |
| ローカル書き込みの失敗（フィード一覧・既読/スター・グローバル設定。「ローカル書き込みの失敗」参照） | ❌（画面を元に戻すので、ユーザーがもう一度操作する） | ✅（分類ごとにまとめて 1 件） |
| `UpdateException`（チェック/ダウンロード/検証/インストールの失敗） | ❌（ユーザーが Updates 設定タブの「再試行」、またはトレイ／Help メニューのアップデート項目（Updates タブを開く）を押した時のみ再試行） | ❌（代わりに Updates タブ（とトレイ／Help メニュー項目のラベル）で提示する——[background-update.ja.md](background-update.ja.md) の「アプリ内アップデート」参照。通知センターに届くのは「更新があります」/「インストール準備完了」という情報通知のみで、上記の `ShowSettingsTab`/`OpenUrl` 経由） |

\* `FeedFetcher` が自動リトライするのは実際のタイムアウト時のみで、`FEED_TIMEOUT_RETRY_COUNT` 回まで追加試行する。
タイムアウト以外の `FeedFetchException`（5xx ステータス等）は同一フェッチ内では再試行しない。

\*\* `sync()` 1回の中で `repeat(SYNC_MAX_RETRY)` が再ループするのは `SyncConflictException` のみで、それ以外の
エラー（`CloudStorageException` を含む）は即座に return する。ここでの「自動リトライ」はループ内の再試行では
なく、後の同期——次の通常の同期か、待ち時間を延ばしながらの `SyncRepository` 自身のやり直し
（[sync-architecture.ja.md](sync-architecture.ja.md) の「失敗した同期のやり直し」）——を指す（ストレージ層の流量制限と読み取りの一時的な失敗のやり直しは除く。「層ごとの処理」参照）。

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
