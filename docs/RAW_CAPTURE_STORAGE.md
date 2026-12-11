# RAW撮影の原本保全とJPEG公開基盤

RAW・RAW+JPEG 撮影の形式別受領、一時 DNG から共有 DNG 原本への引渡し、完成 JPEG の公開境界、共通の撮影優先実行制御、および機械的な再実行手順を定める長期技術設計文書。

製品契約の正本は [原本・編集情報・保存](../specs/storage/spec.md) であり、本書の各基盤の上層契約は以下を正本とする。

- 通常 GPU 保存の確認済取消証明（#365）: [DURABLE_GPU_CANCELLATION.md](DURABLE_GPU_CANCELLATION.md)
- 保存結果不明の照合と別書き出し（#377）: [JPEG_RECONCILIATION.md](JPEG_RECONCILIATION.md)
- 外部 DNG 取り込み（#101 partial）: [DNG_IMPORT_CONTRACT.md](DNG_IMPORT_CONTRACT.md)

自動現像の実行経路および 1024px 私有試験経路は [Issue #670](https://github.com/reitojike/cinematic-camera/issues/670) で撤去済みであり、本書の対象に含めない。

## 設計境界と配置

- 単一 Android アプリ（現行 `minSdk 33`・`CameraX 1.7.0` 固定）、標準 MediaStore・`AtomicFile`・`java.nio.file.Files` を使用する。Room や WorkManager、新しい広範囲ストレージ権限は導入しない。
- 一時 DNG（`original.dng`）・仮 JPEG（`provisional.jpg`）・撮影ごとの台帳は `noBackupFilesDir/raw-captures/<captureId>/` へ固定し、撮影ごとの小さい台帳を `AtomicFile` で更新する。共有への引渡し確認後の DNG はここに恒久保存せず、共有 URI の原本 1 つを参照する。
- 台帳・ファイル・MediaStore を横断する原子 transaction はない。単一 writer と照合による復旧を前提とする。
- 実測前に camera session 使用中の重い decode を許可しない。撮影待ち時間の数値や非協調処理の即時 cancel を保証しない。

## 形式別の保全と受領

| 入力 | 保全する原本 | 内部 JPEG | 共有公開 |
|---|---|---|---|
| RAW+JPEG | 引渡し確認後は共有 DNG の 1 つ | 受領した撮影 JPEG（`provisional.jpg`） | DNG を原本保存、手動現像に成功した JPEG を後から別保存 |
| RAW のみ | 引渡し確認後は共有 DNG の 1 つ | なし。欠落を失敗としない | DNG と、手動現像に成功した JPEG |
| JPEG 単独 | 既存経路（`PhotoPublisher`）の JPEG | この契約の仮 JPEG にはしない | 現行の JPEG 保存を維持 |
| RAW+JPEG の部分成功 | 完了した形式だけ | 完了していれば保全 | DNG 成功時のみ共有原本保存可 |

- RAW / RAW+JPEG だけを永続 stream 保全（`RawCaptureQueue`）へ接続し、JPEG 単独は既存 `PhotoPublisher` の経路を維持する。`PhotoPublisher` の公開済み行も含む rollback と staging cleanup を、RAW の復旧や一時 DNG 解放へ流用しない。
- 受領成功は CameraX の形式別 callback とファイル close・非空通常ファイル検査で記録する。保存成功と RAW decode 有効性は別。
- 古い callback は撮影 UI 状態を変更しないが、その撮影記録に所有されるファイルを削除する理由にはしない。

## 受領台帳と実ファイル保全

### 受領台帳（`CaptureJournal` / `AndroidAtomicJournalStorage`）

- `CaptureJournal` は `noBackupFilesDir/raw-captures/<captureId>/receipt.bin` に、`captureId`、`revision`、期待形式（DNG または DNG+JPEG）、形式別の受領バイト数、phase（`CAPTURING` / `INTERRUPTED` / `FILES_RECEIVED`）、任意の原本 fingerprint（DNG 受領サイズに対応する 32 バイト SHA-256）を保存する。これは callback と close を呼出側が確認した記録であり、ファイル存在や DNG decode 有効性・共有保存成功の証明ではない。
- 台帳は `4KiB`（`4096` bytes）上限の固定レイアウトとし、magic（`0x4343524a` / `CCRJ`）・明示 schema 版・payload 末尾の SHA-256（32 bytes、`JournalEnvelope`）で破損を検出する。台帳 digest は DNG の hash や改ざん防止署名ではない。
- 現行の `CaptureReceiptCodec` は v3 を書き込み（旧 develop-intent flag は 0 固定）、読取は v3〜v4 を受理する。撤去済みの撮影時自動現像意図（v3 の flag=1 または v4）はフレーム検証のみ行って値を破棄する。旧 v1/v2 や未知版・余剰データ・不正 field・サイズ超過・別撮影 ID は読取エラー（`UnrecoverableCaptureException`）とし、上書き・自動初期化せず [原本・編集情報・保存](../specs/storage/spec.md#復旧不能な撮影) の切り離し規則に従う。
- `captureId` は ASCII 英数字・`_`・`-` の `1〜64` 字（`[A-Za-z0-9_-]{1,64}`）に限定する。`AndroidRawCaptureQueue` が root を `noBackupFilesDir/raw-captures` へ固定し、外部から任意 root を受け取らない。root 配下の capture directory および base/`.new`/`.bak` の symlink・redirect を拒否し、入力文字列の絶対 path を台帳へ保存しない。
- 1 process・1 撮影につき 1 つの live journal/writer を保持し、同じ instance の更新を直列化する。複数 instance・process 間の排他は提供しない。更新時は再読して `expectedRevision` を CAS 照合し、重複の同一受領は書込み不要、異なるバイト数や旧 revision は競合（`CaptureJournalConflict`）として止める。
- 書込み API が返った後も全台帳バイト列を読戻し一致確認してから成功を返す。commit 後に応答を失った場合は再読して状態を確認し、旧 revision で上書きしたり、commit 済みかもしれない内容を rollback しない。
- process death 後は `CAPTURING` だけを `INTERRUPTED` に更新し、記録済み受領を保持する。中断後の正しい遅延 callback はその形式の受領を保全できるが、`INTERRUPTED` を自動で `FILES_RECEIVED` へ昇格させない。
- `AndroidAtomicJournalStorage` は標準 `AtomicFile` を使用し、読取は上限付き、base/`.new`/`.bak` のいずれも存在しない肯定的な不在だけを `null` とする。書込み途中で失敗したら `failWrite`、`finishWrite` 呼出後は結果不明として rollback せず扱う。

### 実ファイル保全（`RawCaptureStore` / `RawCaptureOutput`）

- `RawCaptureStore` は信頼できる内部 root と撮影 ID を受け取り、撮影ごとの directory を排他的に新規作成する（`Files.createDirectory`）。directory 作成後・台帳 commit 前に失敗しても、その directory を空という理由で再利用しない。
- 新しい writer は同じ store で新規作成の成功を確認した撮影だけに許可し、再生成や作成 commit の応答喪失から開き直さない。
- `original.dng` / `provisional.jpg` は標準 `Files` API の `CREATE_NEW` / `WRITE` / `NOFOLLOW_LINKS` で開き、既存出力を truncate しない。root・撮影 directory・台帳 sidecar・両 media path の redirect を拒否する。単一 process・撮影ごとに 1 つの live store を所有し、同じ root/ID の store を並立させない。
- 出力 stream handle（`RawCaptureOutput`）は store が形式ごとに所有する。write・flush・close の失敗は handle に永久 latch され、close 再試行で解放できても受領可能には戻らない。成功 callback 確認後に呼出側が close し、所有 handle・正常 close・非空通常ファイルのサイズを確認してから受領台帳へ commit する。close だけでは成功 callback と扱わない。中断は writer 解放と別で、既に開いた正しい handle の遅延受領は保全するが `INTERRUPTED` を成功へ変えない。
- 復旧（`recoverAfterProcessDeath`）は旧 process の writer が消えた後、新しい store から呼ぶ。記録済み形式の存在・通常ファイル・サイズを照合し、不一致や台帳のない既存 directory（空を含む）は台帳を変えず停止する。未記録ファイルを長さから受領済みへ昇格せず、空・途中・未確認ファイルも削除しない。台帳 commit 失敗・応答喪失後は同じ閉鎖 handle と再読した revision で照合し、ファイルを作り直さない。

### 内容識別と読戻し照合（`DngContentVerifier` / `OriginalFingerprint`）

- `DngContentVerifier` は read-only opener を 1 回呼び、自身が stream を close する。`64KiB` buffer で全 byte を SHA-256 へ通し、期待サイズとの過不足、0-read（不進行）、read・close 失敗は成功にしない。停止（`shouldStop`）は open 前、read 前後、close 後に協調確認する。既に blocked な provider read を即時中断する保証はない。
- `verify` は期待 size・hash と全 byte が一致したときだけ返す。コピー先 readback にも利用できるが、URI 所有・pending・公開済み・共有原本の確立を検証するものではない。
- immutable な `OriginalFingerprint` は正のバイト数と厳密な小文字 64 桁 SHA-256 を持つ。最初の hash はその時点の内容識別を設定するもので、撮影直後から初回 hash までの同サイズ改変や DNG decode 有効性を証明しない。一度設定した hash を再計算値で上書きせず、以後の `verifyOriginal` で不一致なら旧台帳と現ファイルを残して停止する。
- `RawCaptureStore.verifyOriginal` / `verifyOriginalTracked` は DNG 受領記録と固定 path を短い lock で snapshot し、lock 外で read-only に hash を計算する。その後、path・受領サイズ・revision を再照合し、fingerprint を readback 付き台帳更新で commit する。hash 中の JPEG 受領などで revision が進んだ場合、古い結果を commit しない。停止 callback は store lock 外だけで呼ぶ。最終の協調停止確認と metadata commit は一括 transaction ではない。

## 公開操作の状態機械と照合

DNG 原本保存と現像 JPEG 公開はそれぞれ独立した操作 ID を持ち、1 操作につき 1 行とする。

- DNG 原本: `operationId = "$captureId:ORIGINAL"`、表示名 `CINEMATIC_${captureId}_$token.dng`、MIME `image/x-adobe-dng`、保存先 `external_primary` / `Pictures/Cinematic Camera/`
- 現像 JPEG: `operationId = "$captureId:RENDERED:$generation"`、表示名 `CINEMATIC_${captureId}_R${generation}_$token.jpg`、MIME `image/jpeg`、保存先 `external_primary` / `Pictures/Cinematic Camera/`

recipe の変更で DNG の公開操作を増やさない。操作 ID、32 桁小文字 hex のランダム token を含む期待名・volume・path・MIME、入力サイズ・検査情報を **insert 前** に台帳へ commit する。通常の再試行では同じ操作 ID を使う。

| 台帳状態 | 動作 | 復旧・失敗時 |
|---|---|---|
| `PREPARED` | insert 未発行。`INSERTING` を台帳 commit・readback してから 1 回だけ insert | `PREPARED` への復旧では未発行が確定。commit 失敗なら API を呼ばない |
| `INSERTING` | insert 結果の URI を台帳へ記録 | 応答前の death は期待名等で照合。候補 1 件の自分の pending 行なら URI を記録して `ROW_RECORDED` へ。候補 0・複数・照合不能は `UNKNOWN`。自動再 insert しない |
| `ROW_RECORDED` | 同じ pending URI と入力を照合し、`COPYING` を先に commit | 完成した内部 source を保持。commit 失敗なら書込みを開始しない。`ROW_RECORDED` は行の特定までであり公開成功を表さない |
| `COPYING` | `64KiB` buffer で bounded copy、全 stream close、同 URI の全 byte readback | 完成内容一致なら再コピー不要。不一致と全 close 成功を確認できた未公開の自分の行だけ再コピー。読取不能・close 不明は停止 |
| `BYTES_COMPLETE` | 検査結果を commit 後、`PUBLISHING` を先に commit してから pending を解除 | commit 失敗なら公開 API を呼ばない |
| `PUBLISHING` | 当該 URI の状態・所有・サイズ・内容識別を確認し、`IS_PENDING=0` へ条件付き update | `pending=0` で一致なら `PUBLISHED`、`pending=1` で完成内容一致なら同じ行の pending 解除を再試行、その他は `UNKNOWN` |
| `PUBLISHED` | 同 URI の公開状態・内容を再確認（DNG は `SHARED_READY` を commit） | 行が後で消えても自動再作成しない。公開済み行を rollback 削除しない。不在・改変は既存状態を保持して例外停止 |
| `UNKNOWN` | 自動操作を停止し、保全と要確認を示す | 元データを保持し、照合できるまで新規 insert・削除・上書きをしない。自動解除しない |

- 期待名や token だけで行の所有を証明しない。URI 形式（`content://media/external_primary/images/media/<正整数>`）・volume・path・MIME・アプリ所有（`OWNER_PACKAGE_NAME`）・pending・trashed・完成内容を照合し、外部の行や他撮影を巻き込まない。
- 復旧ではすべての非 terminal 状態で書込み前に pending・所有を再照合する。未完成の自分の pending 行だけが同じ source からの再コピー対象であり、途中の行を完成扱いにしない。
- 照合 API が必要な情報を得られない場合（owner 列の null・可視性制約・列欠落・null cursor・権限不足・query 例外）、広範囲権限や fallback query を追加せず `UNKNOWN` へ止める。公開済みかもしれない行が見つからない場合も、自動で新しい行を作って補わない。
- DB・台帳と MediaStore を跨ぐ exactly-once 保証は主張しない。不明時に自動停止することで重複公開を避ける。

## DNG原本の共有引渡しと一時コピー解放

公開操作の `PUBLISHED` と、唯一の永続原本にできる `SHARED_READY` を分ける。撮影用一時 DNG と共有 pending DNG が一時的に共存することは許容するが、通常完了後の恒久ミラーを作らない。

### 引渡し状態遷移（`DngPublicationJournal` / `DngHandoffCoordinator`）

| 引渡し段階（実装状態） | 進める条件 | 保全・再開 |
|---|---|---|
| 受領完了（`CaptureReceipt`: `FILES_RECEIVED`） | 形式別 callback、正常 close、非空通常ファイルサイズを台帳へ記録 | ここで撮影 busy を解除可能。hash・readback はまだ待たない。decode 有効性は別判定 |
| 原本識別済み（`CaptureReceipt.originalFingerprint` 記録） | 撮影優先の後段 IO で入力全 byte SHA-256 を計算・台帳 commit し、公開操作を準備 | hash 未完・失敗は受領済み状態のまま保全。重い検証を撮影 busy に含めない |
| 共有書込・検証（`DngPublicationPhase`: `PREPARED`〜`PUBLISHED`） | 上記の公開状態機械に従い、close 後 readback で入力サイズと全 byte SHA-256 一致、pending 解除・公開照合成功 | mismatch・読取失敗・公開不明は一時 DNG を削除せず停止。公開 API 成功だけで進めない |
| `SHARED_READY` | `pending=0`、同一 URI の読取可と全 byte 一致を確認し、`SHARED_READY` を台帳へ commit | 未 commit なら一時 DNG を削除しない。復旧で共有先を再確認 |
| `LOCAL_RELEASE_PENDING` | 一時 DNG の writer・reader lease が 0、内部原本と共有原本の一致を再確認後、`LOCAL_RELEASE_PENDING` を先に commit・readback し、共有先を再確認してから削除 | 同じ撮影の固定 `original.dng` だけを削除。commit 応答喪失ではその呼出し内で削除せず復旧で再照合。削除失敗は後処理待ちとし再公開しない |
| `SHARED_ONLY` | 一時 DNG の不在と共有内容を確認して commit | 以後は共有原本 URI だけを参照し、内部原本を再作成しない。`SHARED_ONLY` は過去の引渡し完了記録であり、現在も共有原本が存在する照会結果ではない |

### 台帳・MediaStore・read lease の契約

- `DngPublicationJournal` は `dng-publication.bin`（`receipt.bin` とは別 file kind）に保存する。`4KiB` 上限・magic `0x4343504a`（`CCPJ`）・現行版 v2 専用（旧 v1 は廃止済みで `UNSUPPORTED_JOURNAL_VERSION`）・payload SHA-256・CAS・commit readback を持つ。`prepare` は同撮影の fingerprint 記録済み receipt を要求し、再 prepare でも既存状態・token を維持し、`fingerprint` 不一致は停止する。
- `MediaStoreDngPendingRows` は `Images/external_primary` へ `IS_PENDING=1` で insert し、API 30 以上（現行 `minSdk 33`）は `QUERY_ARG_MATCH_PENDING=MATCH_INCLUDE`・`QUERY_ARG_MATCH_TRASHED=MATCH_EXCLUDE` で照合する（コード上は API 29 互換の `setIncludePending` 分岐も残存）。`publish` の `update` は owner・期待 metadata・`IS_PENDING=1`・`IS_TRASHED=0` を条件とし更新数 1 を要求する。共有 DNG 削除 API は持たない（`discardPending` は外部取り込み `DngImportTarget` の自作 pending 行限定）。
- `RawCaptureStore.handoffSource(journal)` で同じ公開台帳を 1 回だけ bind し、1 process・1 撮影につき store・journal・coordinator を各 1 つ所有する。同期 IO を UI・CameraX callback thread で呼ばない。
- `verifyOriginal` を含む全内部 DNG reader を process-scoped read lease（`originalReaders`）で数え、生 count は永続化しない。close 成功まで減らさず、同じ process で cancel・世代変更しただけでは lease を消さず実 reader/writer の解放を待つ。process death 後の再起動では旧 process の所有を無効化し、再生成時も台帳を bind して永続 `LOCAL_RELEASE_PENDING` / `SHARED_ONLY` 以後の通常 reader 禁止を再構築する。
- 解放予約中（`reserveOriginalRelease`）と永続 `LOCAL_RELEASE_PENDING` 以後は通常 reader を新規 open できず、予約所有者だけが検証用 read と固定 `original.dng` 削除を行える。
- 未解放 stream がある場合、`DngIoResources` が handle を保持し、`releaseResources` の再試行が成功するまで追加 IO・公開・削除へ進めない。内容不一致と close 失敗が同時に起きた場合も再コピーしない。
- 削除と台帳 commit 間で death した場合は、一時ファイルの有無と共有原本を照合して解放を完了する。共有先が不明・変更済みなら残存一時 DNG を保全し、自動削除しない。一時ファイルが既になく共有先も失われたら原本不在として停止し、保全成功と表示しない。仮 JPEG・別撮影・共有 DNG を一時 DNG cleanup へ渡さない。
- 撮影 busy 解除は受領記録と preview 復帰を基準にし、readback・hash・共有 commit・解放は待たせない。解放処理は撮影優先で遅延可能だが、失敗を隠して二重保存を常態化させない。

## RAW撮影接続とqueue設計

- 新しい RAW / RAW+JPEG だけを `noBackupFilesDir/raw-captures` の専用 stream へ接続する（`CaptureSaveSession.captureRaw`）。JPEG 単独と動画は既存経路を使う。
- `ImageCapture.OutputFileOptions.Builder(OutputStream)` へ `RawCaptureOutput` を渡し、形式別 success callback 後に `RawCaptureSession.received` が明示 close し、正常 close・通常ファイルサイズを確認して受領台帳を commit した後にだけ受領済みとする。エラー・中断で既存 staging cleanup を呼ばず、未確認・途中ファイルもその撮影内に保持する。
- CameraX 内部の一時領域やセンサー処理は変更しない。アプリは提供 stream への出力以降を保全し、callback 前のファイル完成や process kill 前の受領成功を推定しない。request error で close した後に正しい late success が来た場合も、その形式の正常 close と台帳で保全し、撮影全体を成功へ昇格しない。
- `AndroidRawCaptureQueue` は 1 process singleton として撮影ごとの store・journal・coordinator を保持し、Activity 再生成で並立させない。
- executor 構成:
  - 準備: `prepareIo`（単一スレッド `raw-capture-prepare`）
  - close・受領台帳: `completionIo`（2 thread pool `raw-capture-receipt`）上の撮影別直列 `RawCaptureSerial`（blocked close で次の prepare を塞がない）
  - hash・copy・公開: `handoffIo`（単一スレッド `raw-dng-handoff`、初回 hash の read も `DngIoResources` で失敗 close を保持・再試行可能）
  - 復旧走査: `recoveryIo`（単一スレッド `raw-recovery`、`Thread.MIN_PRIORITY`）
- callback の正常 close は store lock 外で行い、続く最新 receipt 再読と受領 commit は `RawCaptureStore.receivedCurrent` の短い store lock 内で行う。初回 hash の最終 fingerprint commit と同じ排他境界を使い、途中で revision が進んでも late 受領を取りこぼさない。未解放 reader がある間は単一 attempt の所有を維持して追加 IO を止める。
- `RawHandoffAdmission`: foreground owner が 0 の間、撮影・録画・Finalize・設定準備・rebind・未解放 writer がある間は handoff を新規開始しない。予約と handoff admission を同じ短い lock で直列化し、開始済み attempt への停止は latch する（blocked な provider IO の即時停止は保証しない）。
- 全形式の受領台帳 commit を撮影 busy 解除の基準にし、共有保存結果は後から別通知する。旧 epoch・別撮影の通知で現在 UI を変更しない。
- foreground 復帰（`RawCaptureQueue.onForeground`）では固定 root 内だけを走査し、既存の live 所有者を再生成しない。旧 process の `CAPTURING` は `INTERRUPTED` へ戻すが、未記録ファイルをサイズだけで受領済みとせず、既知 DNG だけ共有引渡しを再開する。`UNKNOWN` は自動解除しない。公開済み現像出力の回収（最大 8 世代）と復旧不能撮影の切り離し（`unrecoverable.bin`）は [原本・編集情報・保存](../specs/storage/spec.md#撮影フォルダの片づけ) に従う。
- 準備の期限は撮影未開始として止め、issued 後の期限は結果不明として UI 待ちを解除しても control 所有を保持する。実 writer の close 前に handoff 予約を解放せず、Stop・late terminal callback で復旧する。AUTO の late 全受領は control readiness を戻し、manual は既存の preview 再受付・実測を待つ。
- `RawCapturePresentation` は新要求の設定準備開始から通知所有者を切り替え、前撮影の共有通知で現在の表示を上書きしない。queue は弱い observer（`WeakReference`）だけを保持する。

## 完成JPEGの公開境界とencoded snapshot

### 公開台帳・所有権・`OriginalRasterGeometry`

- `RecoverablePhotoPublisher` は完成 private JPEG と公開結果を受け取り、DNG 台帳とは別の `JpegPublicationJournal` で `captureId:RENDERED:generation` を保持する。`renders/<generation>/output.jpg` と `jpeg-publication.bin` だけを使い、DNG・仮 JPEG の保存先や cleanup へ渡さない。
- `JpegPublicationJournal` / `JpegPublicationCodec` は `4KiB`（`4096` bytes）上限・magic `0x43434a50`（`CCJP`）・payload SHA-256・CAS・commit readback を持つ。insert 前 token、共有 URI、入力 DNG の `SharedOriginalReference`、renderer 契約名、recipe schema・固定 payload（UTF-8 `1..1024` bytes。publisher は画作りの意味を解釈しない）、完成 JPEG 検査結果を保存する。
- 現行の `JpegPublicationCodec` の版構成:
  - v3 / v4: 手動原寸保存 `ManualOriginal24Render`（`OriginalRasterGeometry`・出力 fingerprint・適用強度・外部 EV を含み、v4 は顔・露出証跡 `FaceExposureEvidence` を追加）。
  - v1: 未接続の `CompletedRender` 互換（production 契約登録 0。試験表示・顔 `NOT_RUN`/`FAILED`・露出 `DIAGNOSTIC`/`UNKNOWN` では公開を開始しない）。
  - v2: 廃止済み strict 自動現像用であり、読取時に拒否する（`RenderedResultKind.RETIRED_STRICT_ORIGINAL` は ordinal 2 を保持したまま構築・読取を拒否）。
- 新規準備時（`prepare`）に将来の MediaStore URI 分の容量（`"content://media/external_primary/images/media/"` + `Long.MAX_VALUE` 文字数 + UTF 長 2 bytes）を `JpegPublicationCodec.requireRowCapacity` で `4KiB` 上限内に事前確保し、URI 追加で上限を超える要求から行を挿入しない。
- `OriginalRasterGeometry`（手動原寸保存 `ManualOriginal24Render` / `Original24Attempt` で使用）: `sourceWidth` / `sourceHeight` は有効領域・標準 crop 後・物理向き適用前の原寸、`sourceOrientation` は EXIF `1..8`、`sampledWidth` / `sampledHeight` は物理向き適用後・追加リサイズ前の入力画素 grid、`fullCoverage` は全原画素処理完了の報告とする。`covers(output)` は `fullCoverage == true`、かつ `sampledWidth`/`sampledHeight` および出力 JPEG 寸法の両方が物理向き適用後の原寸（`orientedWidth`/`orientedHeight`、orientation ≥ 5 で縦横入替）と一致することを要求する。header 読取だけで `fullCoverage` を立てず、縮小入力の拡大で原寸を代用しない。
- `RenderedJpegFiles` / `AndroidRenderedJpegOperation` は `renders/<generation>/output.jpg` を `CREATE_NEW` / `NOFOLLOW_LINKS` で作成し、producer の write・close 失敗では公開を拒否する。失敗出力のみ `discardFailedOutput` で削除でき、`sealCompleted` 後の出力は削除を拒否する。
- `AndroidRenderedJpegOperation.get` と `JpegOperationOwners.registry.claim` が process 内の同じ `(rootIdentity, captureId, generation)` について単一所有権を共有する。別 owner からの同じ台帳・公開操作への接続は資源 close 後も拒否し、取消や Activity 再生成で別 `AtomicFile` writer を作らない。
- publisher を保持したまま失敗 close を再試行し、未解放中は追加 IO へ進めない。公開済み・不明な操作を新しい token や台帳でやり直さず、公開済み行の削除・rollback・自動再作成もしない（`RenderedJpegRows` / `MediaStoreJpegRows` に削除 API はない）。停止・世代照合 callback（`isCurrent`）は統合側の権威ある状態を参照し、統合側が予約と世代変更を直列化する。
- 本公開境界は `#365`（[DURABLE_GPU_CANCELLATION.md](DURABLE_GPU_CANCELLATION.md)）および `#377`（[JPEG_RECONCILIATION.md](JPEG_RECONCILIATION.md)）の下層として共用される。

### 独立 JPEG 検査と `EncodedJpegSnapshot`

- `EncodedJpegSnapshot.read` は既知の encoded 長が与えられた場合、割当前に `1..32MiB`（`JpegOutputDescription.MAX_JPEG_BYTES`）を検査し、正確な `ByteArray` へ `64KiB` 以下の chunk で読み込み、最後に追加 1 byte で EOF を確認する。short・long・0-read・IO・close・取消の失敗を成功へ変換しない。未知長は従来の `32MiB` 上限・非空を維持する。
- snapshot は配列を内部で生成・所有し、mutable 配列・`ByteBuffer` を返さず、読取専用コピー stream（`SnapshotStream`）・opaque な `ImageDecoder.Source`・SHA-256 fingerprint だけを提供する。snapshot を job や publisher へ cache せず、検査・decode の呼出し終了後は解放可能とする。失敗 close の stream は既存 tracker が保持する。
- `AndroidJpegInspector` は同じ encoded byte 列から hash・全体長・SOI/EOI 完備・JPEG MIME（`image/jpeg`）・寸法・向き・sRGB を検査する。標準 `ImageDecoder` の partial decode を拒否（`OnPartialImageListener { false }`）し、EOI も要求する。Exif Orientation は未指定（framework は `ORIENTATION_UNDEFINED` / 0 を返す）または `ORIENTATION_NORMAL`（1）を通常向き（1）として受理し、回転・反転（2〜8）を拒否する。
- 検査上限は encoded 長 `32MiB`、各辺 `1..32768`、`100MP`（`100_000_000` 画素）、検査用 software bitmap 最大 `64×64` とする。encoded buffer は複製分もメモリを使い、標準 codec 呼出し中の即時 cancel は保証しない。`ImageDecoder` が sRGB と認識したことを検査し、PC JPEG codec の quality・subsampling・embedded ICC の一致や画質 golden 一致はこの境界の合格に含めない。
- コピー先 pending 行は全 byte readback・hash で同じ検査済み内容と確認してから pending を解除する。開始時と公開直前の DNG 全 byte 再照合で不在・読取不能・改変なら停止し、原本の書換え API を持たない。

## 共有原本参照と公開境界の限界

- `SharedOriginalReference` は `content://` URI（UTF-8 `1024` bytes 以下、authority・path 必須、fragment・userinfo 禁止）、`OriginalFingerprint`、参照権の由来 `OriginalGrant`（`APP_OWNED` / `USER_SELECTED`）を持ち、raw path やファイル名だけで同一性を決めない。保存された参照は永続 grant を意味せず、毎回 provider の読取許可を必要とし、書込み能力を持たない。
- `PhotoRollRepository` は MediaStore 原本と Files 選択を区別し、MediaStore 原本では公開済み・非 pending・非 trash・`external_primary` と `OWNER_PACKAGE_NAME` を確認して `APP_OWNED` と `USER_SELECTED` を分ける。他アプリ由来を自アプリ所有と扱わない。
- 再インストール後の旧権限・旧台帳の復元や、URI が変わった場合の探索・自動再関連付けは現行の保証範囲外である（[原本・編集情報・保存](../specs/storage/spec.md#写真ごとの編集情報)）。外部 DNG の明示取り込みでの同 fingerprint 再発見は [DNG_IMPORT_CONTRACT.md](DNG_IMPORT_CONTRACT.md) に従う。
- **非原子性の限界**: アプリの read lease は外部アプリによる共有原本の変更・削除を防がない。最終照合と一時 DNG 削除を跨ぐ外部操作に原子的保証はなく、共有原本の消失まで保護するバックアップではない（恒久二重保存を避ける合意の限界）。原本照合と JPEG 公開も一括 transaction ではなく、最終照合後の外部操作による検知前公開を排除できない。

## 共通実行制御と撮影優先のadmission

- `ManualDevelopPolicy`（旧 `AutoDevelopPolicy`）は、`foreground`・`cameraSessionInUse`・`recordingOrFinalizing`・`rebindInProgress`・`thermalAllowed`・`storageAllowed`・`rendererAvailable`・`memoryBudgetConfirmed` の 8 観測値（およびプレビュー用 `previewMemoryAvailable`）をすべて nullable で受け取り、未確認は安全側（開始不可）とする。policy は実測を行わず呼出側が最新観測を供給し、既定は全条件未確認で開始不可。受付済み処理の継続判定（`continuationBlockers` / `previewContinuationBlockers`）は `MEMORY` 変動のみを除外し、他の停止理由（未知値を含む）は維持する。
- `ManualDevelopCoordinator` / `DevelopExecution`（旧 `AutoDevelopCoordinator`）は 1 process に 1 coordinator を保持し、Activity・camera 再生成で作り直さない。全メソッドは短い `@Synchronized` 状態遷移だけを行い、lock 内で IO や呼出側 callback を実行しない。
- 撮影予約（`reserveCapture`）と開始判定を同じ lock で直列化し、予約が先なら開始不可、開始が先なら実行中 attempt（および GPU プレビュー入力・pending FGS export）へ停止要求を latch し、`DevelopStopHook` で協調停止を伝える。撮影予約は実行中処理の停止・解放を待たない。優先期間終了後にその予約だけを `releaseCapture` で解放し、camera・録画が続く場合は観測を更新してから解放する。
- attempt・予約は参照 identity token で識別し、別 coordinator や旧 attempt の完了で現在 owner を解放しない。停止要求は attempt ごとに latch し条件回復で取り消さない。未知・完了済み・別 owner の attempt は常に停止扱いとする。
- `completeAfterResourcesClosed` は実際に reader・writer・native・GL 資源が閉じた後だけ呼ぶ契約であり、停止要求や例外通知・Activity 再生成だけでは処理枠を解放しない。preview は同じ `DevelopExecution` へ fresh 観測を渡し、queue の手動処理を preview 枠内で await しない。
- GPU プレビュー入力（`tryStartGpuInputPreviewObserved`）は独立した単一 owner 枠を持ち、明示 FGS 原寸保存（`reserveForegroundExport` / `tryStartForegroundExport`）と共存できる一方、撮影予約および他の競合作業とは排他される。開始許可から実 decode 開始までの外部操作は非原子のため、実行直前・工程境界でも `shouldStop` を確認する。この制御だけで native 処理の即時停止・実機資源競合解消・DNG 保存成立を保証しない。
- `ManualDevelopQueue` / `AndroidManualDevelopQueue` は単一 serial IO executor（`manual-develop`、`Thread.MIN_PRIORITY`）を所有する。lazy 初期化時の最初の IO タスクとして `Original24ScratchRecovery.product(noBackupFilesDir)` を後続の全手動保存 IO より先に実行し、失敗時は process owner を保持して `initializationHeld` とし後続手動保存 IO も保留する（再生成で既存 owner を迂回しない）。廃止済み経路の残存台帳（`auto-develop.bin`、旧 1024 経路の `manual-request.bin`）は読み取らず・削除せずそのまま保持する。

## 公式API根拠と採用判断

- [MediaStore](https://developer.android.com/training/data-storage/shared/media): 自分の新規画像と pending 公開を使う。アプリ台帳と共有保存は別 commit。
- [MediaStore query 引数](https://developer.android.com/reference/android/provider/MediaStore#QUERY_ARG_MATCH_PENDING) と [MediaColumns](https://developer.android.com/reference/android/provider/MediaStore.MediaColumns#OWNER_PACKAGE_NAME): pending の明示検索と owner 不明時の停止を使う。
- [アプリ専用領域](https://developer.android.com/training/data-storage/app-specific): 仮 JPEG・台帳を `noBackupFilesDir` へ置き、cache 消去リスクと自動バックアップ混入を避ける。アンインストール・データ消去を越える原本は共有 DNG で保持する。
- [AtomicFile](https://developer.android.com/reference/android/util/AtomicFile): 小さい単位の台帳置換に使う。Room を先行導入せず 1 台帳 1 writer を維持する。
- [Files](https://developer.android.com/reference/java/nio/file/Files): 固定 path の新規作成に `CREATE_NEW` / `NOFOLLOW_LINKS` を明示し、既存ファイルの上書きと symlink 追従を避ける。
- [CameraX OutputFileOptions](https://developer.android.com/reference/androidx/camera/core/ImageCapture.OutputFileOptions.Builder): stream 入力へ `RawCaptureOutput` を接続し、呼出側（`RawCaptureSession`）が明示 close と形式別 callback を別々に確認する（注: 旧固定版 1.6.2 時点の `FileUtil` ソース確認は履歴根拠であり、現行 1.7.0 ソースでの再確認は未実施）。
- [ImageDecoder](https://developer.android.com/reference/android/graphics/ImageDecoder)、[ImageInfo](https://developer.android.com/reference/android/graphics/ImageDecoder.ImageInfo)、[OnPartialImageListener](https://developer.android.com/reference/android/graphics/ImageDecoder.OnPartialImageListener)、[ExifInterface](https://developer.android.com/reference/android/media/ExifInterface): 完成 JPEG の独立検査と未指定 orientation（0 / `ORIENTATION_UNDEFINED`）の扱いに用いる。
- WorkManager は不採用: 永続要求と画素処理の停止能力は別問題であり、撮影優先は起動 scheduler だけでは保証できない。

## 機械的な検証と再実行手順

保存基盤の機械テストと、実端末の受入手順を区別する。素材は非公開の一時領域で扱い、画像・URI・原 metadata・端末識別情報を Git・Issue・PR・CI へ入れない（[PUBLICATION_REVIEW.md](PUBLICATION_REVIEW.md)）。Android CI（[android.yml](../.github/workflows/android.yml)）は lint・JVM 単体試験・debug build に加えて `:app:assembleDebugAndroidTest` で試験 APK を compile するが、CI でエミュレータ試験は実行しない。

### JVM 単体試験（Windows は `./gradlew` を `.\gradlew.bat` へ置換）

```text
./gradlew :app:testDebugUnitTest --tests "dev.cinematic.p0.rawcapture.*" --no-daemon
```

個別実行の例:

```text
./gradlew :app:testDebugUnitTest --tests "dev.cinematic.p0.rawcapture.CaptureJournal*" --no-daemon
./gradlew :app:testDebugUnitTest --tests "dev.cinematic.p0.rawcapture.RawCaptureStoreTest" --no-daemon
```

| 対象領域 | 主なテストクラス | 検証観点と限界 |
|---|---|---|
| 開始制御・共通 owner | `ManualDevelopPolicyTest` / `ManualDevelopCoordinatorTest` / `ManualDevelopQueueTest` / `ManualDevelopStopOwnershipTest` / `AndroidManualDevelopQueueStartupTest` | 観測値の組合せ、同時 start、撮影予約との race、旧・別 owner 完了、停止要求後の未解放、起動時作業コピー回収と旧残存台帳の非干渉。実 CameraX・native 中断・実 OS kill とは別 |
| 受領台帳 | `CaptureJournalTest` / `CaptureJournalPathsTest` / `JournalEnvelopeGoldenTest` | commit 前後失敗、readback 失敗・不一致、破損・未知版・不正 field・サイズ超過、revision 競合、再生成、root・sidecar redirect 拒否。symlink 不可の Windows では redirect 試験のみ skip と記録し Linux CI で確認。標準 `AtomicFile` 実端末動作・fsync・電源断は別 |
| 実ファイル保全 | `RawCaptureStoreTest` | 実一時ファイルへの open・部分 write・flush・close 失敗、台帳 commit 前後失敗、部分成功のバイト列保全、JPEG 先行・RAW のみ・重複通知・旧 revision・別 store handle・未記録ファイル非昇格・既存 directory/file 非再利用・symlink 拒否。再生成は実 OS kill ではなく注入 backend による |
| 内容識別・照合 | `DngContentVerifierTest` / `CaptureJournalTest` / `RawCaptureStoreTest` | 既知 SHA-256 vector、過不足・同サイズ異内容・0-read・open/read/close 失敗、協調停止、64KiB 上限、fingerprint 上書き拒否、hash 中の別スレッド JPEG 受領による revision 競合。初回 hash 以前の同サイズ改変は未対象 |
| pending DNG 確保 | `DngInsertRecoveryTest` | intent/URI commit 前後・readback 失敗、insert 応答前中断の再生成照合、0・複数・foreign・published・trashed・metadata 不一致・query 失敗での `UNKNOWN` 停止、破損台帳の原状停止。native MediaStore 挙動は端末検証に残す |
| DNG コピー・公開・解放 | `DngHandoffTest` | 進行 phase ごとの commit 前後・readback 失敗、同 URI・insert 最大 1・原本少なくとも一方の維持、部分 write・内容改変・pending 解除応答喪失、read/output close 失敗の handle 保持、reader lease・所有予約・削除前後応答喪失、成功時の共有 1・内部 DNG 0・仮 JPEG 不変、公開済み外部削除後の非再作成 |
| RAW 撮影接続 | `RawCaptureSessionTest` / `RawCaptureQueueTest` / `RawCapturePresentationTest` / `RawHandoffAdmissionTest` / `RawCaptureRecoveryCapTest` | 形式別逆順・部分成功・重複・late、受領前の hash・共有 IO なし、未確認 file 非昇格、process 所有非重複、foreground のみ再開、期限後 AUTO late 全受領復帰、新要求時の旧共有通知無効化、予約と admission の race、初回 hash の persistent close 失敗。実 CameraX・センサーとは別 |
| 完成 JPEG 公開境界・snapshot | `RenderedJpegPublicationTest` / `RenderedJpegFilesTest` / `EncodedJpegSnapshotTest` / `JpegOperationOwnersTest` / `JpegPublicationCapacityTest` | 全公開 phase の commit 前後・readback 失敗、insert・publish 応答喪失、部分 copy・readback 改変、未登録契約・不適格状態・recipe/source/世代変更の拒否、原本開始時・公開直前の不在・改変、失敗 close 保持、公開済み非再作成、4KiB URI 容量予約、既知長・未知長 snapshot と mutable 非公開。JVM の JPEG byte 列は protocol fixture であり decode 有効性を主張しない |

### 隔離エミュレータ Instrumentation（使い捨てエミュレータ専用）

本人の端末や既存 AVD では実行しない。`isolated=true`、標準エミュレータ hardware（`goldfish` / `ranchu`）、API 29 以上を要求する。debug app/test APK を対象エミュレータだけに install 後、serial を明示して実行する。

1. **DNG 引渡し・queue smoke（`DngHandoffInstrumentation`）**:

```text
adb -s <isolated-emulator> shell am instrument -w -e isolated true dev.cinematic.p0.test/dev.cinematic.p0.rawcapture.DngHandoffInstrumentation
```

- 合成 byte を新規固有撮影 ID へ保存し、native 公開後の応答喪失から同 URI 採用・原本一致・内部 DNG 0・仮 JPEG 不変・共有 1 を確認し、自作の合成 row だけを再照合後に削除して非再作成を確認する。同じ driver で `CameraProbe` 生成・close と `AndroidRawCaptureQueue` の逆順受領・撮影予約中の hash 抑止・予約解除後の引渡しも確認する。
- 結果は `handoff_smoke=PASS` または失敗 stage・例外型のみとし、URI・端末識別・写真を出力しない。CameraX 実撮影・有効 DNG・実 OS kill・電源断・Pixel 実機の合格とは区別する。

2. **完成 JPEG 公開・codec 検査 smoke（`RenderedJpegInstrumentationTest`）**:

```text
adb -s <isolated-emulator> shell am instrument -w -e isolated true -e class dev.cinematic.p0.rawcapture.RenderedJpegInstrumentationTest dev.cinematic.p0.test/androidx.test.runner.AndroidJUnitRunner
```

- プログラム生成の `16×12` sRGB JPEG で標準 decode・SOI/EOI 切断拒否・EXIF 回転（2〜8）拒否・既知長 snapshot を検証し、合成 DNG byte 列と JPEG のみを新規 MediaStore 行へ作成する。native publish 応答喪失からの同 URI・同内容採用、原本・private JPEG 不変、自作共有 JPEG 削除後の非再作成、同操作の factory 共有と producer close 待ちを確認し、最後に今回作成した合成 URI と固有 private directory のみを除去する。
- 標準 codec 成立・隔離 API の smoke であり、実 DNG 現像・画作り・実 OS kill・電源断・Pixel 実機性能の合格ではない。

### 故障・操作点と確認結果

| 故障・操作点 | 確認する結果 |
|---|---|
| RAW/JPEG callback の逆順・重複・片方失敗・timeout・late | 成功分保全、未完了を昇格しない、旧 callback で現在 UI を変更しない |
| 入力 close・受領台帳 commit 前後の death | 受領済み不変、未確認ファイル保全、cache 依存なし |
| 原本共有保存の open・copy・close・update 失敗 | 一時 DNG・仮 JPEG 不変、DNG 共有と現像状態を分離 |
| readback 短読・同サイズ改変・hash 不一致・台帳 commit 失敗 | 一時 DNG を削除しない、`SHARED_READY` へ昇格しない |
| `SHARED_READY`・解放予約・一時 DNG 削除・完了 commit 前後の death・削除失敗 | 共有先を再照合して後処理、原本再公開なし、通常完了後は共有 1・内部 0 |
| 入力 hash 遅延・同一 process cancel 中の reader・旧 process lease を伴う再起動 | hash を撮影 busy へ含めない、実 reader 解放を待つ、旧 lease count で永久停止しない |
| 現像中 cancel・例外・容量不足・foreground 復帰 | 原本不変、派生途中を公開しない、撮影 busy 待ちなし |
| 公開 intent 前後・insert 応答前・URI 台帳 commit 前後の death | 所有する同操作だけ照合、曖昧なら `UNKNOWN`、重複 insert なし |
| コピー・close・検査前後・pending 解除前後の death・応答喪失 | 完全 JPEG のみ公開、公開済み行を再作成・rollback 削除しない |
| 公開済み行のユーザー削除・volume 不明・複数候補 | 原本保全、`UNKNOWN` または既存完了を維持、自動再公開なし |
| 撮影予約との race・旧世代完了 | 世代隔離、撮影中の新規開始 0 |
| 未知 schema・壊れた台帳・root 外 path | その記録を保全・停止（撮影台帳は `unrecoverable.bin` 切り離し）、他撮影や既存写真を変更しない |
| 処理開始・公開直前の検証へ原本の外部削除・移動・アクセス失効・同サイズ改変を注入 | 当該 attempt の公開 0、同名別原本へ自動付替えなし |

- アプリ内故障点では少なくとも一方の確認済み人工 DNG と仮 JPEG の SHA-256 不変、仮 JPEG 公開 0 件、同一操作の完成 JPEG 最大 1 件を確認する。引渡し・解放が完了すると共有 DNG は 1 件、内部 DNG は 0 件となる。
- 外部削除・改変は原本を復元できる証明とはせず、公開停止と正しい状態表示を確認する。最終照合後から JPEG 公開・一時 DNG 削除までの外部操作は非排他的な限界として別記録し、検知前公開 0 件をテスト合格条件にしない。既存 `PhotoPublisher`・JPEG 単独・動画・設定の回帰 suite も維持する。

## 実機確認の境界と停止条件

合成試験（JVM・隔離エミュレータ）は実機確認の代用にならない。実機（Pixel 等）での確認は本人の都度承認のもとで行い、以下を合成試験と分けて記録する。

- RAW のみ・RAW+JPEG の対応形式を照会し、新 DNG と手動現像 JPEG が共有保存され、仮 JPEG が共有に出ないこと、正常後処理で内部一時 DNG が残らないこと、コピー・readback の時間と一時的な容量増加を確認する。
- 端末・OS・使用アプリの版を区別し、標準 Photo Picker・Files・利用ギャラリーで DNG の一覧・thumbnail・開く・選ぶ可否と、DNG と現像 JPEG が 2 件に見えるかを確認する。片方が表示されないことを未保存と断定せず、MediaStore と原本 readback を別に確認する。
- 原本消失・仮 JPEG の共有露出・重複公開・撮影待ち増加やフリーズがあれば該当接続を停止する。アンインストール・データ消去は内部ファイルを失うため、実機検証で既存ユーザーデータを消去しない。
