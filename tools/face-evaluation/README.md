# 顔検出の独立評価構成（#79）

連続入力とプレビュー影響の製品外準備版は [リアルタイム診断](REALTIME.md) を参照。
実機導入・カメラ実行・配布・採用とは分ける。

ML Kit は第一候補であり未採用。この Gradle project は製品 root settings から include しない。
製品 app、診断 variant、保存/GPU/LibRaw/JNI/UI への参照はない。独立した applicationId、build 出力を使う。
本構成を製品依存や製品 APK に組み込まない。

## 範囲と入力

baseline（検出器なし・容量測定のみ）、mlkit（bundled 16.1.7 の FAST/ACCURATE）、
yunet（OpenCV 4.13.0 と固定 2023mar モデル）を同じ debug・minSdk33・arm64-v8a/x86_64 で比較する。
FAST/ACCURATE は同一 APK の設定差。輪郭・landmark・分類・tracking は無効、minFaceSize は 0.1。
これらは比較設定であり、製品の採用閾値ではない。

アダプターの共通入力は向きを適用済み・不透明・sRGB・ARGB_8888 bitmap。同じ画素を渡す。
入力前の DNG decode、linear→sRGB、crop、縮小、EXIF は本構成で行わない。
実写評価の前には、承認済み原本から PC の `r10h_refine.detect_faces` の
`linear_to_unit → clip → *255 → uint8` と同じ段階の画素を一度作り、入力hash・寸法・
色変換/decode版・crop/向き・source revision を非公開 manifest に固定する必要がある。
埋込JPEGを正本へ流用しない。既存PCスクリプトは変更しない。

YuNet アダプターは、その画素の RGB→BGR、0/25/-25/45/-45度探索、score .5・NMS .3・topK5000、
採用score .75/.85、中心逆変換・整数切捨て・既存の重複抑止を移したもの。
回転後bboxはPC同様に中心だけ逆変換する。完全な回転矩形の外接bboxではない。
PCとの実出力一致は未検証。モデルは repo 外から指定し、build と runtime の両方で
SHA-256 `8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4` を検証する。
新しいモデルへの置換はしない。OpenCV runtime の性能・数値差は比較時に別記録する。

## host とビルド

既存のJDK/SDK/共有Gradleキャッシュを設定し、repo rootから以下を順番に実行する。
同一build領域でGradleを重ねない。モデルは公式 OpenCV Zoo の固定2023marをrepo外へ置き、
`FACE_EVAL_MODEL` 環境変数に指定する。公開モデルの手動取得以外のdownload処理はprojectに含めない。

```powershell
python -B -m unittest discover -s tools/face-evaluation -v
.\gradlew.bat -p tools/face-evaluation :benchmark:verifyEvaluation --no-daemon --max-workers=1
python -B tools/face-evaluation/audit.py
.\gradlew.bat -p tools/face-evaluation :benchmark:dependencies --configuration mlkitDebugRuntimeClasspath --no-daemon
.\gradlew.bat -p tools/face-evaluation :benchmark:dependencies --configuration mlkitplayDebugRuntimeClasspath --no-daemon
.\gradlew.bat -p tools/face-evaluation :benchmark:dependencies --configuration yunetDebugRuntimeClasspath --no-daemon
```

モデル未指定・hash不一致なら YuNet のbuildを失敗させる。容量は同じ条件の完成APKのbytesとbaselineとの差で測る。
APK圧縮済み容量とnative非圧縮容量を区別する。製品容量差やPlay配信サイズ、インストール後サイズとは異なる。
ABI、AGP、build type、署名方式、圧縮/縮小の条件を変えた値と混ぜない。
root製品CIは従来通り必須。本projectの検証は上記の独立コマンドで別途実行する。

## Android 合成評価の実行条件

本人はオフラインでも動くことを重視しつつ、ML Kit の利用・診断ログ通信を許容している。
完全無通信は要件ではない。画像・顔検出結果の送信、製品への組込み・依存採用は別判断。
接続状態の合成黒画像smokeは各方式11回成功済み。実写・Pixel・初回オフラインは未確認。
評価専用のprivate RGBA入力runnerを追加した（製品UI・任意写真pickerなし）。
[入力手順](PRIVATE_INPUT.md)、[公開素材候補](PUBLIC_DATA_CANDIDATES.md)、[再開手順](EVALUATION_PLAN.md)を参照。

ML Kit flavor だけ INTERNET/ACCESS_NETWORK_STATE を持たせ、SDK の通常の診断通信を妨げない。
baseline/YuNet は通信権限を持たない。realtimeだけは後続のライブ診断用CAMERA権限を持つ。
他flavorのカメラ権限、および全flavorの写真・連絡先等の権限は認めない。
`audit.py` で完成 manifest の許可リストを検査する。固定 SDK/runtime/model は変更しない。
Google 向け利用・診断情報（評価用アプリ/端末情報、インストール単位ID、処理時間、
入力形式・解像度、イベント・エラー等）が通信対象。入力画像と顔結果は送信対象にしない。
これは公式説明を基にした許可範囲であり、この固定版の全payloadを観測した証明ではない。

`SyntheticRunner` は黒一色640×480だけを生成し、11回直列に実行する。
明示的な `syntheticRunApproved=true` がない場合に停止するが、provider 初期化は
runner より先に動き得る。引数で通信を遮断できるとは扱わない。
実行前に個人アカウント/写真のない評価環境と `docs/MANAGED_DEVICES.md` の排他を確認し、
#290 の AVD 利用を優先する。実機は都度承認。端末のセキュリティ/ネットワーク設定を勝手に変更しない。

1. 初回オフライン起動で bundled モデルの FAST/ACCURATE が動くか確認する。
2. オンライン時の SDK ログ通信は別項目で記録し、オフライン動作の合否と混ぜない。
3. 各条件で初期化・推論・待機・再起動を分ける。宛先/時刻/量だけで暗号化payloadやIPCの内容を断定しない。
   画像/顔結果や想定外データの送信が疑われる場合は中断して確認する。raw capture は公開しない。

排他取得済みの評価エミュレーターを明示指定し、各 FAST/ACCURATE/MULTI を別プロセス起動する。
対象評価packageのforce-stop後に `am instrument -w -e syntheticRunApproved true -e mode FAST
org.cinematic.evaluation.mlkit.test/org.cinematic.evaluation.SyntheticRunner` を実行する。
ACCURATEはmodeだけ変更、YuNetはmode MULTIと `org.cinematic.evaluation.yunet.test` を使う。
終了bundleのresultまたはerror_typeを確認し、失敗を0件成功と扱わない。baselineは容量用で実走対象外。
結果はtarget appの内部files/synthetic-results.jsonlに保存される。取得先もrepo外とし、公開ログへ貼らない。
`first-call` は新しい detector の最初の呼出し、`warm` は同一detectorの後続10回。
OS cache・SDK provider初期化を含む process cold は別測定し、first-callだけでcold完了としない。
初期化時間、SDK呼出しのwall時間（ML Kitは非同期待機込み、YuNetは5方向のdetect合計）、
adapter時間（SDK入力変換・回転・結果変換込み）、bitmap複製を含むtotal時間を別記録する。
DNG decodeや元画像縮小はtotalに含まれない。GPU/CPU kernelだけの推論時間とは異なる。
OpenCV Java detector に公開closeがないため、反復してdetectorを作らずプロセス終了で資源を解放する。
ML Kit の中断待ちはSDK完了までdrainしてからbitmapとdetectorを解放する。

## 結果と正解ラベル

JSONL schema=1、sampleは合成IDまたは非公開用opaque ID、detector版、geometry、寸法、phase、iteration、初期化/処理時間、
status、boxes（x,y,width,heightの入力pixel座標）を保持する。FAILED/CANCELLED/NOT_RUNを成功0件にしない。
例外message・写真名・パスは出力しない。runnerは同期で所有し、別sourceへの非同期公開は行わない。
private runnerは入力hash・manifest hash・revisionを記録し、集計で人ラベルとの一致を要求する。

host `evaluate.py` は画像を読まず、人のラベルと結果のJSONだけを読む。すべての入出力はGit checkout外に限定する。
label形式は `authority: human`、`split: tuning または held-out`、`samples` の各IDに
`geometry`, `size: [width,height]`, `condition`, `boxes` を記録する。
曖昧/完全遮蔽/極小顔の扱いと対象条件は本人が先に定め、確定できない画像をこの単純な全対象評価へ混ぜない。
YuNetをラベル生成の正解にはしない。`--iou` は必須で既定値なし。
最大対応数の1対1照合でTP/FN/FPを数え、重複検出はFPとする。同じ画像の反復を精度件数へ水増ししない。
失敗回数を別計上し、反復間の検出差は自動平均せず停止する。条件別に時間のn/median/p95を返す。
結果に現れる各detectorについて、人ラベルにある全条件を必ず出力する。結果行がない条件も
`expected_samples` と `unscored_samples` に含め、未評価を検出漏れFNや成功0件へ変換しない。
全失敗の条件は未評価のまま、状態別件数のみを記録し、精度件数・時間へ含めない。
CLIでは比較予定の全detector IDを `--detector` で明示する（FAST/ACCURATEも別ID）。
行がまったくないdetectorも全条件を未評価として残し、空の結果も `coverage_complete: false` にする。
予定外のdetector、重複／空のID、空ラベルはエラー。予定表なしの既存Python APIだけは
従来どおり結果に現れるdetectorを使い、空結果を拒否する。比較にはCLIの予定表を使う。
`coverage_complete` は全画像に成功結果があるという意味のみで、精度・性能の合格ではない。
集計は採用合格を判定せず、`adoption: UNDECIDED` を維持する。
少数sampleでp95を安定性能の根拠にしない。

```text
python evaluate.py --results <repo外の結果> --labels <repo外の人ラベル> --output <repo外の新規集計> --iou <事前合意値> --detector mlkit-16.1.7-FAST-min0.1-no-tracking --detector mlkit-16.1.7-ACCURATE-min0.1-no-tracking --detector yunet-2023mar-8f2383e4-opencv4.13.0-pc-multi-v1
```

画像・顔切抜き・画像別値・個人用パス・元JSONLはGit/公開Issue/PRへ載せない。
集計にも少人数条件から個人を推測できる値があり得るため、公開前に本人が確認する。
`.gitignore` は補助であり、写真の保管場所は必ずrepo外。個人写真の新規読み取りは未許可。

## ライセンスと未取得項目

- [ML Kit入力・SDK](https://developers.google.com/ml-kit/vision/face-detection/android)、
  [Terms](https://developers.google.com/ml-kit/terms)、[data disclosure](https://developers.google.com/ml-kit/android-data-disclosure)。
  モデル同梱は無通信保証ではない。SDKはWebサンプルのApache licenseとは分け、GoogleのAPI条件と推移依存のnoticeを確認する。
- [YuNet MIT](https://github.com/opencv/opencv_zoo/blob/main/models/face_detection_yunet/LICENSE)、
  [OpenCV Apache-2.0と第三者通知](https://github.com/opencv/opencv/blob/4.13.0/LICENSE)。
  モデルとruntimeのlicenseは別。AAR/JAR内のlicense/notice/third_party_licensesを座標別にAPKへ収載する。
  `assets/dependency-inventory.tsv` に実解決版・artifact hash・notice件数を記録する。
  件数0やnative内部の第三者通知などを含む網羅性の確認は配布前ゲートとして残し、収載だけで法務確認済みとはしない。
- 未取得: 実写精度、PC/Android出力一致、初回offline/IPC/通信、Pixel cold/warm、PSS/native/graphics、
  電力/熱、撮影/保存競合、mask被覆/背景漏れ、顔測光とguardの画作り。すべて未合格。
  Camera2撮影補助、製品接続、採用閾値、依存採用、写真送信、リリースは本人の後続判断。

## Play 配信版の試行構成

`mlkitplay`（別applicationId）を評価専用flavorとして追加。依存は公式指定の
`play-services-mlkit-face-detection:17.1.0` とモデル可用性APIの
`play-services-base:18.11.1`。bundled16.1.7/YuNet固定値、製品依存は変更しない。
Play 版を含む全6 flavorを同じverifyEvaluation/auditの対象とする。写真アクセス権限は追加しない。

Play版は検出前にModuleInstallClient.areModulesAvailableでモデル存在を確認し、
未取得ならNOT_RUN / MODEL_UNAVAILABLEを記録する。空検出成功へ変換しない。
製品接続時と同じ条件を試すため、Play版のmanifestに
`com.google.mlkit.vision.DEPENDENCIES=face` を指定し、Play Storeからの
インストール後にモデルの自動取得を要求する。完成manifestの指定は `audit.py` で確認する。
検出設定・入力変換・SDK待機・顔枠変換はbundled版と共用し、Play版でのみ可用性を確認する。
SDK providerの利用診断通信は従前のML Kit許容範囲であり、無通信保証ではない。
既存runnerはNOT_RUNで打切り、実行成功として報告しない。
可用性確認はadapter/total区間に含み、SDK検出区間には含まない。

[公式モデル可用性API](https://developers.google.com/android/guides/module-install-apis)と
[顔検出公式ガイド](https://developers.google.com/ml-kit/vision/face-detection/android)を参照。
初回モデル取得・オフライン動作・実機計測は未実施。
固定画像の連続実行と UID 統計の採取手順は [Play 版連続実行](PLAY_CONTINUOUS.md) を参照。
ローカル判定UIとAndroid内部導線の準備は [review](review/README.md) と
[Android導線設計](review/ANDROID_DESIGN.md) に記録する。


### Android comparison 初期実装

`comparison` は bundled ML Kit FAST/ACCURATE と YuNet を同じ画像で評価する別IDの評価用APK。
容量比較用4flavorとは分ける。realtime準備版追加後のverifyEvaluation/auditは合計6flavorを検査する。
端末内JPEG/PNG選択、3方式の枠表示、方式ごとの見逃し/誤検出の明示判定、app-private保存、
集計だけの書出しを実装した。Play SDKはこのUIに含めない。製品/GPU/原本保存経路は非接続。

2026-11-16の準備検証: 5flavor app/test APK + lint、comparison記録/集計JVM10件成功。
既存host34件は33成功・symlink作成権限の環境エラー1（assert/skip変更なし）、HTML合成8件成功。
この時点のbuild単独ではnative UIの合格とは扱わない。後続の合成Android実走の範囲は下記追補を参照。
実写評価-readyや製品採用-readyとは扱わない。個別承認前に配布・実機操作をしない。
詳細と残りの実行試験は [Android導線](review/ANDROID_DESIGN.md) を参照。


2026-11-16追補: [合成Android実行試験](review/ANDROID_DESIGN.md#合成android実行試験2026-11-16) の2phaseが成功。
生成JPEGのEXIF/色・原本非変更、同VMの画面再作成、入力保持、重複、即時取消、
明示force-stop後の新PIDでの判定復元、合成枠の座標、破損recordロックを確認した。
実picker、SDK処理途中取消、実写真精度、Pixelの実測は引き続き未検証。実機/配布は個別承認待ち。


P2追補: 非公開RGBA入力の検証済みhash重複拒否、PNG後の取消再確認、ストア共通queueによるowner交代の直列化を追加。
評価専用で製品の写真open・原本・JPEG保存の変更はない。追加2methodと既存2phaseの合成Android回帰、
5flavor build/lint・JVM10件成功。host36件は35成功・既存Windows symlink権限エラー1。
DB確定処理開始後の取消完全保証ではなく、確定直前まで確認する。詳細はAndroid導線文書。
