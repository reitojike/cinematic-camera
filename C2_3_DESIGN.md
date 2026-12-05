# C2-3 録画開始の競合修正 設計（下書き完成版）

タスク #17。作業ブランチは `refactor/c2-3-recording-start-race`、コード確認の基準は main の `7c1ced27`。CameraX は `app/build.gradle.kts:165` の **1.7.0** を固定する。C2 の3つ目の PR 1本で、マイク権限経路と開始タイミングの制御を扱う。

完成版の検証記録（2026-11-30、Muse）: 本書の行番号・経路の主張は基準コミットの実コードで再確認した（`MainActivity` の権限 launcher と `record`、`CameraProbe.startRecording` のガード、`CineRecorder.start`、`bind` 内コールバックと mailbox 供給順、`DeadlineSlot` と `close` の 1697 行、CI の `.github/workflows/android.yml:76`）。あわせて候補2の前提になる2点を新規に確認した: (1) `CaptureSample`（`CaptureState.kt:45–49`）はセンサー時刻を持たない。(2) `SENSOR_INFO_TIMESTAMP_SOURCE` はコードベースのどこでも読んでいない。詳細は「候補2の実現可能性の検証（コード確認）」に記す。Gradle・実機試験は未実行（この工程は設計まで）。

Issue では Pixel 9a の別アプリ確認で初回の映像停止らしき事象を1回観測し、後続の再現試行は0/2だった。発生時の動画は未検証で、CameraX 内部の再開完了と開始要求の前後関係も未計測。以下の行番号は基準コミットのコードを読んで確認した値で、実機の観測は Issue の記録による。[Issue #547](https://github.com/reitojike/cinematic-camera/issues/547)

## 現行コードの確認

| 箇所 | 実装で確認したこと |
| --- | --- |
| `MainActivity.kt:24,65–78` `onCreate` 内の `record` とマイク権限 launcher | 写真一覧を開く処理中でなければ、音声オンかつ未許可のときだけ `pendingAudioRequest` を立てて権限要求する。それ以外は直接開始する。結果で保留を読み出して解除し、`reportAudioPermission` に通知する。許可・保留あり・`!photosPending` で即 `probe.startRecording()`。 |
| `CameraProbe.kt:720–739` `startRecording` / `reportAudioPermission` | CINE、bound、controlReady、非 busy、非 recordingBusy、cineSession あり、温度制限なし、Lifecycle STARTED 以上、出力向き適用成功で `cine.start` に進む。STARTED は RESUMED より手前でも成立する。 |
| `CineRecorder.kt:38–51,82–97` `start` | 録画ゲートを確認し、音声オンならマイク権限を再確認する。開始トークンを確保して、出力先作成 → `FileDescriptorOutputOptions` → `prepareRecording` → 音声オンなら `withAudioEnabled` → `pending.start(main)`。アプリ側に音声初期化完了待ちはなく、`VideoRecordEvent.Start` は開始要求と別に受信する。 |
| `MainActivity.kt:96–118,131–133` `onStart/onResume/onPause/onStop/onDestroy` と `CameraProbe.kt:680–691,741–762` `onHostStarting/onForeground/onBackground` | pause と stop から背景処理を呼び、録画を停止する。STILL にはプレビュー停止と復帰時の再 bind がある。CINE では進行中の制御待ちがある場合に制御を無効化して `controlReady` を落とすが、待ちがなければ既存の開始条件が残りうる。CINE は `bindToLifecycle`（`CameraProbe.bind` の 1179 行）で CameraX に連動する。前景処理は RAW 側の復帰と保留 bind を扱う。 |
| `CameraProbe.kt:991–1005,1062–1097,1136` `bind` 内の `onCaptureCompleted` | bind で `epoch` を進め、Preview の `setSessionCaptureCallback` で PREVIEW/VIDEO_RECORD の結果を観測する。結果に bind 世代、`frameNumber`、コールバック時の `elapsedRealtime` を付け、露出 mailbox を経て Main で現世代かつ未 close のとき反映する。露出の供給は 1105–1108 行の診断サンプリングより前。 |
| `LiveControlQueue.kt:52–69` `PreviewExposureMailbox.offer/drain`、`CaptureState.kt:71–88` `PreviewExposureSamples.observe/sample` | mailbox は配送をまとめ、ISO と SS の有効値を軸別に保持する。`observe` は旧世代や非増加フレームを除く。表示の値は軸ごとに元の受信時刻を保持する。 |
| `CaptureScreen.kt:491–494` `exposureKeyValue`、`ExposureValuePresentation.kt:20–50` `exposureValuePresentation` | bound 時の軸別サンプルを現在時刻と比較する。期限切れの厳密な境界は **経過 > 2,000 ms**。ちょうど 2,000 ms は期限切れ条件に該当しない。サンプル欠落・世代違いは別状態。 |

権限結果の配送から `onResume` までに STARTED のガードを通りうる、というのが Issue の競合の見立て。期限切れは有効な軸のサンプル更新の途絶を示す。映像エンコーダへのフレーム供給停止や、その原因の特定には追加観測が要る。

## 候補2の設計案

- 保留は Main スレッド上で1件だけ管理する（所有者は `CameraProbe`、「実装の置き場所」参照）。未許可の録画操作で要求 ID と現 bind 世代を保持し、権限結果と CINE の前景化を待つ。順序はどちらが先でも扱う。ダイアログに伴う最初の pause/stop は同じ往復として扱い、重複通知で状態を進めない。Activity の破棄・再生成をまたいで録画の意図を復元しない。
- 許可・前景の両方がそろった時点で待機を開き、単調時計の境界と現世代のフレームの下限を取る。開始実行時にも Activity の RESUMED、要求 ID、世代、CINE、マイク許可と音声希望、画面の有効性を確認する。既存の `startRecording` のガードはそのまま通す。
- 露出 mailbox の Main 側 drain が候補の接続点。同じ世代で `observe` が実際に採用した新しい有効な ISO または SS の結果を使う。Main に届いた時刻ではなく元の結果を評価する。世代は再 bind の識別に使えるが、同じ bind のまま CameraX 内部で再開する場合は変わらない。フレーム番号の増加は既読・逆順の除外に使えるが、再開前に撮像済みで遅延配送された結果にも成立しうる。コールバック受信時刻も同じ限界を持つ。
- 遅延配送の除外案は、既存コールバックの `SENSOR_TIMESTAMP`（現状は `CameraProbe.kt:1113,1124` の診断等）を候補に添え、対象カメラが `SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME` のときだけ、待機を開いた時点の `elapsedRealtimeNanos` より後に撮像された結果を採用すること。比較可能性と欠損時の挙動を実装着手時に確認する。これは前景復帰後の撮像を示す条件であり、内部のセッション切替完了通知や録画パイプラインの準備完了には相当しない。タイムスタンプの時計が不明、または値が欠落する場合は受信時刻で代用しない。
- 開始条件がそろったら Main 上で保留を先に消費して期限を解除し、開始を1回だけ要求する。既存ガードで拒否された場合の自動再試行は0回。権限拒否、明示的な画面離脱（写真一覧・文書ピッカーを開く操作を含む）、モード・カメラ・動画設定の変更による再 bind、接続停止、音声オフ、待機開始後の再背景化、破棄で取り消す。ダイアログ往復中の重複操作は同じ権限要求にまとめる。許可後の再操作は保留を消費・解除した上で扱い、待機中は復帰確認を飛び越えて開始しない。取り消し後の権限結果は権限表示だけ更新する。
- サンプル待機の上限は、許可と復帰がそろってから **2,000 ms（暫定）**。露出表示で供給途絶を扱う既存の時間尺度を使った UX 上の上限で、復帰所要時間の実測値ではない。期限時刻以上で処理された結果は採用しない。期限切れでは保留を解除し、開始0回のまま再操作を案内する。ダイアログで利用者が選択する時間はこの待機に含めない。遅延ジョブの発火順と独立に、結果処理時も絶対期限を確認する。
- 既に権限あり、または音声オフで保留のない録画操作は `MainActivity.onCreate` の直接経路を維持する。追加のサンプル待機や期限を課すのは権限往復に対応する1件だけ。

## 候補2の実現可能性の検証（コード確認）

候補2の合図は「前景復帰後に撮像された結果」であり、識別の要はセンサー時刻の比較である。基準コミットで確認した前提と、必要な追加は次のとおり。

- `CaptureResult.SENSOR_TIMESTAMP` は現状、診断文字列（`CameraProbe.kt:1113`）と `SimulationFrame`（1124行）でのみ使われ、合図に使う `CaptureSample` には載っていない。`CaptureSample`（`CaptureState.kt:45–49`）のフィールドは epoch / frame / receivedAtMs / request / actual / frameDurationNs / intent のみ。したがって候補2には `CaptureSample` へのセンサー時刻（ns）の追加と、`onCaptureCompleted` の構築箇所（`CameraProbe.kt:1066` 付近、既に同じ `result` から `SENSOR_TIMESTAMP` を読んでいる場所）での設定という、範囲の閉じた変更が1つ必要になる。mailbox と `PreviewExposureSamples.observe` は `CaptureSample` をそのまま運ぶため、配送経路の変更は要らない。
- 時刻の比較可能性は対象カメラの `CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE` に依存する。`REALTIME` のときだけセンサー時刻は `SystemClock.elapsedRealtimeNanos` と同じ時計・単位（ns）で比較できる。`UNKNOWN` の場合は比較できない。この特性値は現行コードのどこでも読んでいない。読み取りの置き場所は、カメラ ID ごとに `CameraCharacteristics` を列挙している `CameraReports.read`（`CameraReport.kt`）に寄せるのが既存パターンに沿う（値を持ち回る場合は `CameraReport` へのフィールド追加）。bind 時に `Camera2CameraInfo` から読む方法でもよいが、二重管理を避け実装時にどちらか一方に決める。
- フレーム番号の下限だけでは不十分であることの裏付け: `PreviewExposureSamples.observe`（`CaptureState.kt:71–88`）は `candidate.frame <= latestFrame` を除くが、復帰前に撮像され未配送だった結果は、未観測のフレーム番号を持ちうるためこの条件を通りうる。mailbox は配送をまとめる（`LiveControlQueue.kt:52–69`）ため、遅延配送は構造上ありうる。よってセンサー時刻の比較を採用条件の必須とし、フレーム番号は補助に留める。センサー時刻が欠落（null）または時計が `REALTIME` でない結果は、受信時刻で代用せず不採用とする（下書き既定どおり）。
- 結論: 候補2は、対象カメラで `REALTIME` が確認できることを条件に、追加変更が「`CaptureSample` への1フィールド追加＋特性値の読み取り1箇所＋後述のゲート新設」に閉じて実現可能と判断する。`REALTIME` でない場合は候補1へ切り替える条件に該当する。Pixel 9a の対象カメラでの実値は未確認であり、実装 PR の最初の確認項目とする（ JVM 試験では代替できない）。

## 実装の置き場所（接続点の確定）

- 保留の所有者は `CameraProbe` とし、状態遷移だけを担う純粋な保持クラス（新規ファイル、Main スレッド閉じ）を置く。理由: 合図の発生源（mailbox の drain と `observe` の採用点）、世代（epoch）、専用 `DeadlineSlot`、開始実行（`startRecording`）、前景・背景の通知（`onForeground` / `onBackground`）がすべて `CameraProbe` 側にあり、`MainActivity` 側に置くと合図の配送に新しい跨ぎが増える。既存の `StillResumeIntent` や `PendingBindControls` と同じく、純粋クラスにすれば JVM 単体テストで状態遷移を固定できる（既存の `PreviewExposureSamplesTest` 等と同型）。
- `MainActivity` の変更は委譲のみに閉じる: `record` の権限要求分岐で保留の作成を probe へ依頼し、マイク権限 launcher の結果では直接 `probe.startRecording()` を呼ばず、結果と保留の有無を probe へ渡す（現行の `reportAudioPermission` の拡張）。保留のない通常経路（権限取得済み・音声オフ）は現行どおり直接開始する。
- 合図の接続点は、`bind` 内の drain 処理で `previewExposureSamples.observe` が新しいフレームを採用した直後（`CameraProbe.kt:1092–1098` 付近）。採用されたサンプルのセンサー時刻が待機開始時点より後であることをゲートが判定し、開始可否を決める。診断サンプリング（1105行以降）とは独立で、露出表示の意味は変えない。
- 期限は専用 `DeadlineSlot`（C2-2 節のとおり既存と共用しない）。時計は `SystemClock.elapsedRealtime`（ms）で統一し、`CaptureSample.receivedAtMs` や既存の期限と同じ基準にする。センサー時刻の比較だけ ns 単位で行う。
- 期限切れ・取り消し時の利用者への見せ方は、`reportAudioPermission` の拒否時と同じ `event(...)` のメッセージ経路で「開始しなかったため再操作が必要」と案内する。新しい UI 状態は作らない。

## タイムアウト設計の確定事項と残件

- 上限 2,000 ms（暫定）の起点は「許可と前景復帰の両方がそろった時点」で確定する。ダイアログ表示中の時間は含めない。期限の判定は遅延ジョブの発火時だけでなく、結果処理（合図の評価）時にも絶対期限で行う。
- 2,000 ms は露出表示の鮮度尺度の流用であり、復帰所要時間の実測ではない。実装 PR の Pixel 確認で「復帰→復帰後最初の有効サンプル採用」までの経過時間を記録し、実測が上限に近い場合は上限値そのものを判断材料として本人へ上げる（勝手に延ばさない）。
- 期限切れは失敗ではなく仕様上の打ち切りとして扱い、開始0回・保留解除・再操作の案内で終える。自動リトライはしない。

## 候補1へ切り替える条件

実装前の確認で、既存観測経路に限定して復帰前の遅延配送を排除できない、対象カメラで撮像時刻を比較できない、または結果と復帰の対応付けに CameraX 内部の操作・強制再 bind・表示や静止画の広範な改修が必要と分かった場合は、候補1を採る。権限往復と離脱の区別を安定して扱えない場合や、Pixel の通常復帰で待機の期限切れが繰り返され、現実的な待機上限では自動開始を維持できない場合も切り替える。候補1は許可結果で保留を解除し、自動開始0回、次の有効な前景での録画操作で1回の開始要求とする。採否と判断根拠は Issue / PR に記録する。

## 候補3・4の採否

- 候補3は `MainActivity.onResume` と `CameraProbe.onForeground` に開始の位置を移す案だが、両関数はセッション再開完了を受け取らない。前景化は候補2の必要条件とし、開始には結果の到着も求める。
- 候補4は `CameraProbe.startRecording` の共通ガードに表示鮮度を足すため、権限取得済みの開始にも遅延や拒否とその案内が必要になる。また `exposureValuePresentation` で新鮮とされるサンプルは最大2,000 ms前の同世代の値であり、権限往復の前の値でも通りうる。

## 目的への効き方

候補2は、マイク許可コールバックからの即時録画要求を **0回** にし、前景復帰後に撮像された結果が少なくとも **1件** 確認されるまで開始要求を出さない。期限内に条件を満たした要求の開始は **最大1回**、期限切れ・取り消しは **0回**。候補1は権限結果に起因する自動開始を廃止し、再操作へ移す。これにより、権限結果だけで CameraX の復帰途中に開始が割り込む経路を閉じる。

観測できるのは復帰後の撮像結果とアプリの開始要求の順序まで。CameraX 内部のすべての再構成と開始が重ならないこと、録画中の供給が途切れないこと、元の事象の原因解消はこの条件からは証明できない。元の再現試行は0/2のため、修正後に Pixel で正常に保存できた回数は確認手順の結果として記録する。

## C2-2 との関係

C2-2 は PR #574（merge `7265ab79`）。`CameraProbe.kt:70–94` の `DeadlineSlot.cancel/arm` は Main 上の Job 所有権と bind 世代を確認し、`close`（1684行、1697行）で親 Job を取り消す。既存の `previewWait/photoDeadline/controlTimeout/exposureFlush`（103–119行）は静止画・制御の期限で、候補2の合図は `bind` の結果配送から得られる。タイマーを共用すると再 arm が別の処理を取り消すため、候補2では同じ scope の専用 slot を使う。世代が変わると `arm` の action 自体が実行されないため、bind・停止・close 等の無効化側でも保留と専用 slot を解除する。設計上、既存期限の意味・値・取り消し順序に変更は不要。実行時の干渉は未検証。

## 試験計画と実装順

1. PR 1本で、まず対象カメラの `SENSOR_INFO_TIMESTAMP_SOURCE` と `CaptureSample` へのセンサー時刻の供給を確認し、候補2の採否を決める（`REALTIME` でなければ候補1）。候補2では `CameraProbe` に純粋な保留ゲートと専用期限を追加し、権限結果・復帰・露出サンプルを接続する。候補1では許可結果からの開始呼び出しを除去する。出力準備や Recorder の設定は既存の経路を使う。
2. JVM 単体テストは、保留ゲートの純粋クラスに対する新規テストファイル（既存の `PreviewExposureSamplesTest` と同型、偽時計と開始回数の観測点を使う）で固定する。未許可の操作→許可→復帰→有効サンプルで各段階の開始回数を `0/0/0/1` とし、復帰が結果通知より先の順も固定する。保存済みサンプル、旧世代、復帰前撮像の遅延配送（フレーム番号は新しいがセンサー時刻が待機開始以前）、センサー時刻の欠落、同一フレーム、重複通知、期限直前とちょうど期限、期限後の到着を検証する。拒否、離脱、モード変更、再操作、再背景化、停止、破棄と期限ジョブの競合を検証し、消費・取消後に遅延イベントで再始動しないことを固定する。あわせて `CaptureSample` のセンサー時刻が mailbox と `observe` を経ても保持されることを既存テストの拡張で確認する。候補1では許可と復帰で0、再操作で1。権限取得済み・音声オフでは通常の1操作で開始要求1回を確認する。
3. 承認後の Pixel 9a 確認で、権限未許可からの初回を権限状態を戻して複数回（下書きでは3回を提案）、権限取得済みの2回目以降、拒否と離脱を観測する。許可結果・復帰・結果採用・開始要求・Recorder Start/Finalize の順序と経過時間を記録する。成功例では開始要求と Start が各1件、Finalize のエラーなし、保存された動画をデコードできること、映像の静止区間とタイムスタンプ、音声トラックと再生を確認する。候補1では再操作前に開始0件を確認する。実機での配送順、撮像時刻の比較、映像と音声の実ファイルは JVM の状態遷移試験とは別の検証項目。
4. 実装 PR では `git diff --check` と `./gradlew :app:lintDebug :app:testDebugUnitTest :app:assembleDebug --no-daemon` を確認する。試験コードを変更する場合は CI で `:app:compileDebugAndroidTestKotlin` を含むコンパイル成功を確認する。現行 Android CI は `.github/workflows/android.yml:76` の1ステップで `:app:assembleDebugAndroidTest` を明示実行しており、androidTest のコンパイルはそのステップの成功で確認できる。この設計ではコード読解と文書差分を確認し、Gradle・実機試験は未実行。

## 実装着手時の承認（判断項目 #75、2026-11-30）

次の3点を承認済みとし、Pixel 9a の確認は後続のローカル工程で行う。

1. **候補2の条件付き採用**: 実装 PR の冒頭で対象カメラの `SENSOR_INFO_TIMESTAMP_SOURCE` が `REALTIME` であることを確認し、満たせば候補2、満たさなければ本書の切り替え条件に従って候補1へ倒す。この条件付き採用を事前に承認しておけば、実装が途中で止まらずに進む。推奨は条件付き採用の承認。
2. **待機上限 2,000 ms（暫定）の承認**: 実測に基づかない暫定値であることを承知のうえで採用し、Pixel 確認の実測で見直しの要否を判断する。
3. **Pixel 9a 確認の回数**: 権限未許可からの初回を権限状態を戻して3回、という下書きの提案の承認（再現率が低い事象のため、回数は確認の強さに直結する）。

実装では bind 時に Camera2CameraInfo で特性値を確認する。許可結果だけでは開始せず、ダイアログ往復の背景通知とその後の復帰通知を待つ。
