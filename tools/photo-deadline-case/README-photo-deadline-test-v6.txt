写真期限（photoDeadline）遅延コールバックケース v6 — cameraserver 停止方式
========================================================================

これは何か
----------
通常 JPEG 撮影で、終端コールバックが期限（controlBudgetMs、下限 3,002ms）より
後に到着したとき、期限が一度だけ遷移し（CAPTURE_RESULT_UNKNOWN がちょうど1回）、
その後の遅延コールバックで保存が完走することを、GPU-A（エミュレーター）で
確認するための専用ケース一式です。実行は1回だけを想定します。

受け渡し方法とファイル配置（v6 から GitHub ブランチ経由）
--------------------------------------------------------
受け渡しは Google Drive の ZIP ではなく、GitHub の専用ブランチ
verify/photo-deadline-case 経由です（基点: main 7c1ced2）。ブランチ内の配置:

- app/src/androidTest/java/dev/cinematic/p0/PhotoDeadlineLateCallbackTest.kt
    テスト1ファイルの追加のみ（製品コードの変更なし）。
- tools/photo-deadline-case/run-photo-deadline-case-v6.ps1
    ホスト側ドライバ。前提チェック→計装起動→停止→再開→復帰確認→合否判定までを
    行い、証跡を photo-deadline-case-v6-output\ に残します。
    終了コード: 0=PASS、1=FAIL（製品側）、2=方式不成立／環境要因。
- tools/photo-deadline-case/README-photo-deadline-test-v6.txt
    本書。

このブランチは main へマージしません。確認が終わったら削除するか、そのまま
PR 用のブランチとして使います。ローカル側はブランチを pull して使ってください
（パッチの適用は不要です）。

v5 からの変更点
--------------
方式（cameraserver 停止・READY/GO ハンドシェイク・最長シャッター・合格条件・
報告内容）は v5 から一切変えていません。変更は次の3点だけです。

1. テストのアクセス層を実在 API に修正（v5 のコンパイル失敗の修正）。
   v5 は存在しないファサード dev.cinematic.p0.testing.PhotoRollProbeAccess と
   selectModeForTest / selectFormatForTest のような *ForTest メソッドを前提に
   書かれており、:app:compileDebugAndroidTestKotlin が未解決シンボルと型推論
   エラーで失敗しました。v6 では v4 の実績パターンに戻し、MainActivity の
   private field "probe" をリフレクションで取得して CameraProbe の実在メソッド
   （capture / selectMode(CaptureMode) / selectFormat(Int) /
   selectExposure(CaptureKey, Int)）と実在プロパティ（stillExposure /
   exposureChoices / busy / bound / controlReady 等）を直接使います。
   shell() も v4 と同じく UiAutomation 経由です（v5 の ProcessBuilder 方式は
   使いません）。診断出力も実在プロパティのみで構成しています。
   あわせて、駆動の回復手順を v5 のクラス説明どおり（UNKNOWN に固定されたら
   モード往復で再駆動する。v4 の実績手順）にコードを合わせました。
2. ホストスクリプトの $Pid 名前衝突の修正。
   v5 スクリプトの関数パラメータ [int]$Pid が PowerShell の自動変数 $PID と
   衝突し、Windows で実行が止まりました。パラメータ名を $CamPid に改名して
   います（PowerShell の変数名は大文字小文字を区別しないため、スクリプト
   本体の $cameraPid とも見分けられる名前にしています）。ロジックは v5 と
   同一です。v5 のときにローカル側で作った実行用コピーは使わず、本スクリプト
   をそのまま使ってください。
3. 受け渡し方法の変更（上記。Drive ZIP → GitHub ブランチ）。

方式（Claude 監査で確定した事項）
--------------------------------
- アプリのプロセスは一切止めない。v1〜v4 はアプリを SIGSTOP したため期限
  タイマー（同じプロセス内の Main コルーチン）も止まり、再開後の順序がキュー
  次第になって本番状況を再現していなかった。v5 以降ではアプリとタイマーは通常
  どおり動き、遅れるのはカメラ結果だけ（本番の状況そのもの）。
- 遅延の注入は adb root で cameraserver を SIGSTOP/SIGCONT する。対象を
  cameraserver とする根拠:
  - アプリからの要求と結果の単一のチョークポイントであり、止めれば結果の
    配送だけが遅れ、アプリ側の処理（期限・保存）は通常どおり進む。
  - AOSP 系イメージでプロセス名が安定している（camera provider の名前は
    ビルド依存で変わり得る）。
  - スタックの上位を止めるため、保持中にカメラ側のエラー検出・切断経路も
    一緒に凍り、「結果だけが遅れる」状況を最も素直に作れる。
- 共有 AVD は従来どおり read-only 起動を維持すること。本ケースはシステム
  イメージへの書き込みを必要としない（root の用途は cameraserver への
  シグナル送信のみ）。スナップショットの保存で共有 AVD を上書きしないこと。

トリガー配置についての設計判断（処方からの唯一の変更点と、その証明）
------------------------------------------------------------------
監査の処方は「シャッター前に停止 → 撮影発行」でしたが、製品コードを読むと
capture() は takePicture の前に撮影設定の受付（requestSnapshot の ACK）を
必要とし、その待ちは制御側の期限（写真期限と同じ controlBudgetMs の式）が
守っています（CameraProbe.kt: capture() の accepted 経路と
captureFiles のガード、beginControl / expireControl / failCapturePreparation）。
このため capture() より前にカメラを止めると:
- 保持時間が予算未満: 受付は間に合うが、再開直後に結果が返り、写真期限の
  発火には届かない（UNKNOWN は出ない）。
- 保持時間が予算以上: 受付期限を超過して CAPTURE_PREPARATION_FAILED となり、
  takePicture 自体が発行されない。遅れて届いた受付応答は token の照合で
  破棄されるため、遅延コールバックも保存も起きない。
どちらの保持時間でも写真期限のケースにはならず、「停止を発行より前に置く」
配置は成立しません。そこで v5 以降では、停止のトリガーを
CAPTURE_PREPARATION_ACK（受付完了＝期限の arm と takePicture の直前にある
最後の観測可能点）に置きます。あらかじめ開いた root シェルから即時に
SIGSTOP を送るため、停止は単発要求がカメラ側で処理される間ずっと効いて
おり、処方の不変条件（アプリを止めない／タイマーが進む／カメラ側だけが
遅れる）はすべて満たします。

あわせて、テストはシャッターに最長（製品ポリシーの上限 1 秒）を選びます。
既定設定では単発要求の処理時間（フライト）が約 425ms（GPU-A 実測）しか
なく、検知→停止の着地が際どくなります。露光 1 秒ではフライトが約 1 秒以上
になり、期限予算も製品の式どおり 5,002ms になるため、着地に十分な余裕が
生まれます。期限の対象経路（通常 JPEG 撮影の photoDeadline）は変わりません。

事前確認（起動前にローカル側で必ず実施）
--------------------------------------
共有 AVD のシステムイメージが adb root 可能かを確認してください。
google_apis 系（Play 版でないもの）と AOSP default イメージは可、
Google Play 版イメージは不可です。

1. AVD を通常どおり read-only で起動する。
2. イメージ種別の記録:
     adb shell getprop ro.build.type          （userdebug なら root 可）
     adb shell getprop ro.build.fingerprint
3. root の確認:
     adb root
     adb shell id                               （uid=0(root) と出ること）
   - "adbd cannot run as root in production builds" と出る、または uid=0 に
     ならない場合は、そのイメージでは本方式は使えません。起動せず、
     「方式不成立（adb root 不可）」として Muse へ報告してください。
     ホストスクリプト自体も同じ確認を最初に行い、満たさなければ計装を
     起動せず終了コード 2 で終わります。
4. cameraserver の存在確認:
     adb shell pidof cameraserver               （PID が返ること）

既知の情報: GPU-A 用 AVD（dot-base-aosp37）は tag.id = default（AOSP 系、
Google Play 版ではない）、abi x86_64、target android-37.0 であることを
2026-11-29 に config.ini の読み取りで確認済みです。adb root は可能な
見込みですが、実際に adb root を使った記録はまだないため、上記の事前確認が
初の実地確認になります。

実施手順
--------
1. ブランチ verify/photo-deadline-case を pull する（基点は main 7c1ced2。
   パッチ適用は不要）。
2. コンパイル確認: ブランチ（Draft PR）の CI で
   :app:compileDebugAndroidTestKotlin を含むコンパイルが通っていることを
   Muse が確認してから実行を依頼します。ローカル側でもインストール前に
   ビルドを通してください:
     .\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
3. アプリとテスト APK をインストールする。
4. 上記の事前確認を行う。
5. ホストスクリプトを実行する（ブランチ内の配置から）:
     powershell -ExecutionPolicy Bypass -File .\tools\photo-deadline-case\run-photo-deadline-case-v6.ps1
   スクリプトの流れ: 前提チェック（root/PID。満たさなければ方式不成立で
   中止）→ 計装開始 → READY 検知 → root シェルを開き GO を立てる →
   CAPTURE_PREPARATION_ACK 検知で即 SIGSTOP → /proc で停止状態 T を確認 →
   予算下限＋3 秒まで保持（保持中は cameraserver の PID 変化＝再起動を監視）
   → SIGCONT（try/finally で保証。確認できなければ通常の adb shell から
   再試行）→ 計装終了待ち → カメラ復帰確認 → 証跡保存と合否判定。
   証跡は既定でスクリプトと同じフォルダの photo-deadline-case-v6-output\
   に出ます。
6. カメラ復帰の確認: スクリプトが自動で (a) cameraserver の PID が同一で
   停止状態でないこと、(b) service check media.camera が found を返すこと、
   (c) dumpsys media.camera が応答することを確認し host-log.txt に記録
   します。加えて、アプリを開いてプレビューが再開すること（または通常撮影
   が1回正常にできること）を目視で確認してください。自動確認が取れても
   プレビューが戻らない場合は、その旨を報告に明記してください。

合格／不合格／方式不成立の切り分け
----------------------------------
- PASS（終了コード 0）: ログの順序が CAPTURE_SINGLE_ISSUED（この直前に期限が
  arm される）→ CAPTURE_RESULT_UNKNOWN ちょうど1回 → CAPTURE_FILE_CALLBACK
  → SAVED（uri= あり）→ CAPTURE_COMPLETE で、二重遷移がなく、カメラが
  復帰していること。
- FAIL（終了コード 1、製品側）: 停止がフライト中に効いていたことが確認
  できるのに上記の連鎖が崩れている場合。例: UNKNOWN の後に
  CAPTURE_LATE_ERROR / CAPTURE_LATE_CALLBACK_ERROR が出る、UNKNOWN が
  2回以上、保存されない。
- 方式不成立（終了コード 2）: 次のいずれか。製品の不具合としては扱わない。
  - adb root 不可（事前確認で判明した場合は起動自体をしない）。
  - cameraserver の PID が取れない、または保持中に PID が変わった
    （watchdog 等による再起動が疑われる）。
  - CAPTURE_FILE_CALLBACK が停止の確認より先に到着していた（停止の着地が
    フライトに間に合わなかった）。
  - CAPTURE_PREPARATION_FAILED が出た（設計前提と異なる挙動。ログ一式を
    Muse へ送ってください）。
  - 再開後にカメラが復帰しない。

報告手順（実行後にローカル側が戻すもの）
--------------------------------------
次を Muse へ戻してください:
- photo-deadline-case-v6-output\ 一式（host-log.txt、instrument.txt、
  logcat-cinematic.txt、logcat-full.txt、logcat-stream.txt）。
- 合否判定に使うログ抜粋: 次のイベントを時刻順に、タイムスタンプ付きで
  抜粋したもの（台帳・チャットへの転記用）。
    CAPTURE_PREPARATION_ACK（受付完了）
    CAPTURE_SINGLE_ISSUED（期限の arm の直後に出る発行マーカー）
    CAPTURE_RESULT_UNKNOWN（期限の遷移）
    CAPTURE_FILE_CALLBACK（遅延した終端コールバック）
    SAVED（uri= を含む行。PUBLISHED 相当）
    CAPTURE_COMPLETE
- カメラ復帰確認の結果（自動確認の成否と、目視確認の結果）。

注意: 生ログ・端末のシリアル等の識別子・個人のパスは、PR コメント等の
公開物に載せないでください（抜粋は上記のイベント行に限り、アプリ側の
ログはもともと token を伏せ字で出力します）。一式は従来どおり Google
Drive「Muse ローカル受け渡し」経由で共有してください。

検証状態の明記
--------------
- テストが参照するシンボルはすべて、基点 main 7c1ced2（origin/main）の
  ソースで1つずつ照合済みです（照合結果は Muse 側の報告にあります）。
  対象パス app/src/androidTest/java/dev/cinematic/p0/
  PhotoDeadlineLateCallbackTest.kt は main に存在しない新規ファイルです。
- テストコードのコンパイル自体は Muse の VM ではできないため、ブランチの
  CI（:app:compileDebugAndroidTestKotlin を含む）で確認します。CI が通って
  いない状態では実行を依頼しません。
- ホストスクリプトの PowerShell 構文は、作成環境に PowerShell がないため
  実行検証はできていません（v5 の実績ある構造を踏襲し、変更は $Pid 改名と
  バージョン表記のみです）。
- 期限の発火条件・遅延コールバックが照合で破棄されないことは、製品コード
  （CameraProbe.kt の armPhotoDeadline と isCurrent）を Muse 側で読み取り
  確認済みです。単体テストのカバー範囲については別途報告があります。
