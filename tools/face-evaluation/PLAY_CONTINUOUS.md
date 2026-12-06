# Play 版 ML Kit の固定画像連続実行（#588 / A2）

評価 APK の手順。以下の adb 手順、UID 統計の形式・更新タイミング、Play 版の実行は対象 Pixel で未検証。端末操作の承認を得たセッションで使用する。

## 窓の前に準備する

`tools/face-evaluation` の `:benchmark:assembleMlkitplayDebug` と
`:benchmark:assembleMlkitplayDebugAndroidTest` で作った評価 APK とテスト APK を対象ユーザーにインストールする。
実行例の `serial`、`user`（Android の数値ユーザー ID）、`image`（承認済みの端末外 JPEG）を設定する。
入力は正立済み（EXIF 回転に依存しない）の不透明な sRGB JPEG とし、FAST / minFaceSize 0.1 で実際に顔が検出されることを短時間実行で確認する。
既存の黒画像などの合成素材は顔検出の成立確認には使えない。本経路用に検出実績のある既存テスト画像は確認できていない。

```bash
adb -s "$serial" install --user "$user" -r benchmark/build/outputs/apk/mlkitplay/debug/benchmark-mlkitplay-debug.apk
adb -s "$serial" install --user "$user" -r -t benchmark/build/outputs/apk/androidTest/mlkitplay/debug/benchmark-mlkitplay-debug-androidTest.apk
app=org.cinematic.evaluation.mlkitplay
runner="$app.test/org.cinematic.evaluation.SyntheticRunner"
adb -s "$serial" shell -T "run-as $app --user $user sh -c 'umask 077; mkdir -p files && cat > files/play-continuous.jpg'" < "$image"
adb -s "$serial" shell am instrument --user "$user" -w -e playContinuousApproved true -e action prepare "$runner"
```

`prepare` は必要に応じて ModuleInstall で導入を要求する。`INSTALL_PENDING` なら時間をおいて同じコマンドで確認し、`status=READY` と `INSTRUMENTATION_CODE: -1` が揃ってから進む。
導入要求の受付とモデルの利用可能状態は別であり、`FAILED` や未導入なら窓を開始しない。観測の前に導入通信が落ち着くまで待つ。
[Google の ModuleInstall ガイド](https://developers.google.com/android/guides/module-install-apis)

## UID の送信累計と推論結果を採取する

承認済みの画像と導入済みモジュールを使い、`snapshot_play_uid.sh` の出力は Git 管理外の非公開ディレクトリに保存する。各スナップショット先の親ディレクトリは事前に作成しておく。

```bash
./snapshot_play_uid.sh "$serial" "$user" "$out/before"
adb -s "$serial" shell am instrument --user "$user" -w -e playContinuousApproved true -e action run "$runner" > "$out/inference.txt"
./snapshot_play_uid.sh "$serial" "$user" "$out/after"
```

短時間確認は同じ `run` コマンドで `"$runner"` の直前に `-e durationSeconds 30` を追加する。既定は 600 秒。
端末の単調時計で期限まで順次推論を開始し、期限直前に開始した最後の処理は完了まで待つ。
スナップショット間には instrumentation の起動・終了と採取の余裕も含まれるため、UTC 記録と `elapsed_ms` で実際の境界を確認する。
`inference_count` が完了した推論回数 N、`frames_with_faces` が顔を検出した回数、`total_faces` が総検出数。
`SUCCESS` と `INSTRUMENTATION_CODE: -1` に加え N > 0、`frames_with_faces > 0` を確認する。
N = 0、検出なし、異常終了、結果自体が欠落した実行は観測成立と扱わない。

スクリプト内の UID 読み出しは `adb -s "$serial" shell pm list packages -U --user "$user" <パッケージ>`。
評価アプリ `org.cinematic.evaluation.mlkitplay` と GMS `com.google.android.gms` の完全一致行の `uid:` を
`uids.tsv` に保存する。続けて `adb -s "$serial" shell dumpsys netstats --poll` で更新を要求し、
`adb -s "$serial" shell dumpsys netstats --full --uid` で UID 履歴を保存する。
各ファイルの `UID stats:` → `Complete history:` 内で各 UID の `tag=0x0` の行を探し、
ネットワーク識別子・set ごとの全履歴バケットの `tb=`（送信バイト数）を加算し、UID ごとに開始・終了の累計を記録する。
タグ別履歴を足すと二重計上になり得る。出力形式や権限を確認できない場合は 0 と推定せず採取不能とする。
履歴の保持期間による脱落、統計のリセット、UID 変更、再起動、カウンタの減少があるサンプルは差分に使わない。
生の dump は UID 以外の端末情報も含むため公開しない。
[AOSP の netstats dump 実装](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/service-t/src/com/android/server/net/NetworkStatsService.java)、
[AOSP の履歴欄の実装](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/framework-t/src/android/net/NetworkStatsHistory.java)

対照窓とセッション終端でも同じスクリプトを使う。対照窓は同じ画面のまま推論を止めて同じ長さとし、GMS の送信増分を比較する。
実際に使った入力を JPEG 品質 90 で符号化したバイト数 S を別途記録する。
評価アプリ UID の増分 T_app と S の比較、参考値 T_app ÷ N、GMS 対照との差、セッション終端の再読は決定記録 #357 に従う。
確認が終わったら端末上の作業コピーを削除する。

```bash
adb -s "$serial" shell run-as "$app" --user "$user" rm -f files/play-continuous.jpg
```
